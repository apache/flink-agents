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
package org.apache.flink.agenticstreams.integrations.chatmodels.openai;

import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Setup for Azure OpenAI Chat Completions.
 *
 * <p>{@code model} (inherited from {@link BaseChatModelSetup}) is the Azure deployment name, not
 * the underlying OpenAI model name. The underlying model name can be supplied via {@code
 * model_of_azure_deployment}. It labels token-usage metrics, and it is also the name native
 * structured-output capability is judged on, since the deployment name carries no model
 * information. Leaving it unset means no deployment is judged capable.
 *
 * <p>Entries in {@code additional_kwargs} override matching setup fields before validation. Pass a
 * flat map of overrides to {@code chat} to change one request.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @ChatModelSetup
 * public static ResourceDescriptor azureOpenAIModel() {
 *   return ResourceDescriptor.Builder.newBuilder(AzureOpenAIChatModelSetup.class.getName())
 *           .addInitialArgument("connection", "myAzureOpenAIConnection")
 *           .addInitialArgument("model", "my-gpt4o-deployment")
 *           .addInitialArgument("model_of_azure_deployment", "gpt-4o")
 *           .addInitialArgument("temperature", 0.3d)
 *           .addInitialArgument("max_completion_tokens", 500)
 *           .build();
 * }
 * }</pre>
 */
public class AzureOpenAIChatModelSetup extends BaseChatModelSetup {

    private static final Logger LOG = LoggerFactory.getLogger(AzureOpenAIChatModelSetup.class);

    public AzureOpenAIChatModelSetup(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                new AzureOpenAISetupConfiguration(
                        descriptor.getInitialArguments() == null
                                ? Map.of()
                                : configurationArguments(descriptor)));
    }

    private AzureOpenAIChatModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            AzureOpenAISetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.model = configuration.get(AzureOpenAISetupConfiguration.MODEL);
        if (configuration.get(AzureOpenAISetupConfiguration.MODEL_OF_AZURE_DEPLOYMENT) == null) {
            LOG.warn(
                    "model_of_azure_deployment is not set; token usage metrics will not be recorded"
                            + " for this Azure OpenAI deployment '{}'.",
                    this.model);
        }
    }
}
