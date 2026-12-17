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
package org.apache.flink.agents.integrations.chatmodels.openai;

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Chat model setup for the OpenAI Chat Completions API.
 *
 * <p>Responsible for providing per-chat configuration such as model, temperature, tool bindings,
 * and additional OpenAI parameters. The setup delegates execution to {@link
 * OpenAICompletionsConnection}.
 *
 * <p>{@code reasoning_effort} is unset by default. One exception: OpenAI documents some models as
 * calling functions through Chat Completions only with {@code reasoning_effort} set to {@code none}
 * ({@code gpt-6-luna} and {@code gpt-6-sol}). A request to one of these models that carries at
 * least one tool, counting the tools added for skills and sub-agents, is sent with {@code
 * reasoning_effort} set to {@code none} unless it is configured, directly, as an {@code
 * additional_kwargs} entry, or in the call's parameters. The model and the tools are the request's
 * own, so a per-call {@code model} or tool list decides. A configured value is always sent as
 * given.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * public class MyAgent extends Agent {
 *   @ChatModelSetup
 *   public static ResourceDescriptor openAI() {
 *     return ResourceDescriptor.Builder.newBuilder(OpenAICompletionsSetup.class.getName())
 *             .addInitialArgument("connection", "myOpenAIConnection")
 *             .addInitialArgument("model", "gpt-4o-mini")
 *             .addInitialArgument("temperature", 0.3d)
 *             .addInitialArgument("max_completion_tokens", 500)
 *             .addInitialArgument("strict", true)
 *             .addInitialArgument("reasoning_effort", "medium")
 *             .addInitialArgument("tools", List.of("convertTemperature", "calculateBMI"))
 *             .addInitialArgument(
 *                     "additional_kwargs",
 *                     Map.of("seed", 42, "user", "user-123"))
 *             .build();
 *   }
 * }
 * }</pre>
 */
public class OpenAICompletionsSetup extends BaseChatModelSetup {

    private static final String REASONING_EFFORT_KEY =
            OpenAICompletionsSetupConfiguration.REASONING_EFFORT.getKey();
    private static final String NO_REASONING_EFFORT = "none";

    // Models whose OpenAI model page states: "Chat Completions supports function calling only with
    // `reasoning_effort` set to `none`." Source of truth:
    // https://developers.openai.com/api/docs/models/gpt-6-luna and
    // https://developers.openai.com/api/docs/models/gpt-6-sol
    //
    // Matched exactly rather than by a "gpt-6" prefix: other GPT-6 models reject "none" (for
    // example gpt-6.2-astra) or call tools through the Responses API only, so "none" would either
    // fail the request or turn reasoning off without making tool calls possible.
    private static final Set<String> MODELS_CALLING_TOOLS_ONLY_WITHOUT_REASONING =
            Set.of("gpt-6-luna", "gpt-6-sol");

    private final OpenAICompatibleSetupConfiguration configuration;

    public OpenAICompletionsSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                new OpenAICompletionsSetupConfiguration(configurationArguments(descriptor)));
    }

    OpenAICompletionsSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            OpenAICompatibleSetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.configuration = configuration;
        this.model = configuration.model();
    }

    /**
     * Sends the request as {@link BaseChatModelSetup#chat(List, List, Map, Object)} does, adding
     * the default {@code reasoning_effort} described on this class when the request needs it. The
     * default is chosen for each request from its tools and from its model after {@code
     * modelParams} is applied. {@link #chat(List, Map, Map)} sends through this method too.
     */
    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        return super.chat(
                messages, tools, withDefaultReasoningEffort(tools, modelParams), outputSchema);
    }

    /** {@code modelParams}, or a copy with the default added when the request needs it. */
    private Map<String, Object> withDefaultReasoningEffort(
            List<Tool> tools, Map<String, Object> modelParams) {
        Map<String, Object> request = getParameters();
        if (modelParams != null) {
            request.putAll(modelParams);
        }
        Object model = OpenAICompatibleSetupConfiguration.requestModel(request);
        Object additional = request.get("additional_kwargs");
        if (request.containsKey(REASONING_EFFORT_KEY)
                || (additional instanceof Map
                        && ((Map<?, ?>) additional).containsKey(REASONING_EFFORT_KEY))
                || tools.isEmpty()
                || !(model instanceof String)
                || !requiresNoReasoningForTools((String) model)) {
            return modelParams;
        }
        Map<String, Object> withDefault =
                modelParams != null ? new HashMap<>(modelParams) : new HashMap<>();
        withDefault.put(REASONING_EFFORT_KEY, NO_REASONING_EFFORT);
        return withDefault;
    }

    boolean requiresNoReasoningForTools(String model) {
        return MODELS_CALLING_TOOLS_ONLY_WITHOUT_REASONING.contains(model);
    }

    @Override
    public Map<String, Object> getParameters() {
        return configuration.modelParameters();
    }
}
