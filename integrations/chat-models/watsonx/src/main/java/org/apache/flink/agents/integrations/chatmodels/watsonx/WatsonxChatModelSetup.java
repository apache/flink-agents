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
package org.apache.flink.agents.integrations.chatmodels.watsonx;

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.tools.Tool;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Chat model setup for IBM watsonx.ai. */
public class WatsonxChatModelSetup extends BaseChatModelSetup {

    public static final String DEFAULT_MODEL = "ibm/granite-4-h-small";

    private final Map<String, Object> parameters;

    public WatsonxChatModelSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                WatsonxSetupConfiguration.fromArguments(
                        descriptor.getInitialArguments() == null
                                ? Map.of()
                                : configurationArguments(descriptor)));
    }

    private WatsonxChatModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            WatsonxSetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.model = configuration.get(WatsonxSetupConfiguration.MODEL);
        this.parameters = copyParameters(configuration.modelParameters());
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            @Nullable Map<String, Object> modelParams,
            @Nullable Object outputSchema) {
        return super.chat(
                messages,
                tools,
                WatsonxSetupConfiguration.parseOverrides(modelParams),
                outputSchema);
    }

    @Override
    public Map<String, Object> getParameters() {
        return copyParameters(parameters);
    }

    private static <K> Map<K, Object> copyParameters(Map<K, ?> kwargs) {
        Map<K, Object> copy = new HashMap<>();
        kwargs.forEach((key, value) -> copy.put(key, copyValue(value)));
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map) {
            return copyParameters((Map<?, ?>) value);
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            ((List<?>) value).forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        return value;
    }
}
