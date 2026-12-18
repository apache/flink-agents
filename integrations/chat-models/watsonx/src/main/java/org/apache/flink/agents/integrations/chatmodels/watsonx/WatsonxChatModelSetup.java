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

import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.integrations.chatmodels.watsonx.WatsonxSetupConfiguration.ADDITIONAL_KWARGS;
import static org.apache.flink.agents.integrations.chatmodels.watsonx.WatsonxSetupConfiguration.EXTRACT_REASONING;
import static org.apache.flink.agents.integrations.chatmodels.watsonx.WatsonxSetupConfiguration.MAX_TOKENS;
import static org.apache.flink.agents.integrations.chatmodels.watsonx.WatsonxSetupConfiguration.MODEL;
import static org.apache.flink.agents.integrations.chatmodels.watsonx.WatsonxSetupConfiguration.TEMPERATURE;

/** Chat model setup for IBM watsonx.ai. */
public class WatsonxChatModelSetup extends BaseChatModelSetup {

    public static final String DEFAULT_MODEL = "ibm/granite-4-h-small";
    public static final double DEFAULT_TEMPERATURE = 0.1;

    private final Double temperature;
    private final Integer maxTokens;
    private final boolean extractReasoning;
    private final Map<String, Object> additionalKwargs;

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
        this.model = configuration.get(MODEL);
        this.temperature = configuration.get(TEMPERATURE);
        this.maxTokens = configuration.get(MAX_TOKENS);
        this.extractReasoning = configuration.get(EXTRACT_REASONING);
        this.additionalKwargs = copyAdditionalKwargs(configuration.get(ADDITIONAL_KWARGS));
    }

    private static <K> Map<K, Object> copyAdditionalKwargs(Map<K, ?> kwargs) {
        Map<K, Object> copy = new HashMap<>();
        kwargs.forEach((key, value) -> copy.put(key, copyValue(value)));
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map) {
            return copyAdditionalKwargs((Map<?, ?>) value);
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            ((List<?>) value).forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        return value;
    }

    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> params = new HashMap<>();
        params.put(MODEL.getKey(), model);
        params.put(TEMPERATURE.getKey(), temperature);
        params.put(EXTRACT_REASONING.getKey(), extractReasoning);
        if (maxTokens != null) {
            params.put(MAX_TOKENS.getKey(), maxTokens);
        }
        if (!additionalKwargs.isEmpty()) {
            params.put(ADDITIONAL_KWARGS.getKey(), copyAdditionalKwargs(additionalKwargs));
        }
        return params;
    }
}
