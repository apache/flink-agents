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

import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.utils.StringValidationUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Setup for Azure OpenAI Chat Completions.
 *
 * <p>{@code model} (inherited from {@link BaseChatModelSetup}) is the Azure deployment name, not
 * the underlying OpenAI model name. The underlying model name can be supplied via {@code
 * model_of_azure_deployment}. It labels token-usage metrics, and it is also the name native
 * structured-output capability is judged on, since the deployment name carries no model
 * information. Leaving it unset means no deployment is judged capable.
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

    private final String modelOfAzureDeployment;
    private final Double temperature;
    private final Integer maxCompletionTokens;
    private final Boolean logprobs;
    private final Map<String, Object> additionalKwargs;

    public AzureOpenAIChatModelSetup(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);
        this.model = StringValidationUtils.requireNonBlank(this.model, "model");

        this.modelOfAzureDeployment = descriptor.getArgument("model_of_azure_deployment");
        if (this.modelOfAzureDeployment == null || this.modelOfAzureDeployment.isBlank()) {
            LOG.warn(
                    "model_of_azure_deployment is not set; token usage metrics will not be recorded"
                            + " for this Azure OpenAI deployment '{}'.",
                    this.model);
        }

        this.temperature =
                Optional.ofNullable(descriptor.<Number>getArgument("temperature"))
                        .map(Number::doubleValue)
                        .orElse(null);
        if (this.temperature != null && (this.temperature < 0.0 || this.temperature > 2.0)) {
            throw new IllegalArgumentException("temperature must be between 0.0 and 2.0");
        }

        this.maxCompletionTokens =
                Optional.ofNullable(descriptor.<Number>getArgument("max_completion_tokens"))
                        .map(Number::intValue)
                        .orElse(null);
        if (this.maxCompletionTokens != null && this.maxCompletionTokens <= 0) {
            throw new IllegalArgumentException("max_completion_tokens must be greater than 0");
        }

        this.logprobs =
                Optional.ofNullable(descriptor.<Boolean>getArgument("logprobs")).orElse(false);

        Map<String, Object> additional =
                Optional.ofNullable(
                                descriptor.<Map<String, Object>>getArgument("additional_kwargs"))
                        .map(HashMap::new)
                        .orElseGet(HashMap::new);
        this.additionalKwargs = additional;
    }

    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> params = new HashMap<>();
        if (model != null) {
            params.put("model", model);
        }
        if (modelOfAzureDeployment != null) {
            params.put("model_of_azure_deployment", modelOfAzureDeployment);
        }
        params.put("logprobs", logprobs);
        if (temperature != null) {
            params.put("temperature", temperature);
        }
        if (maxCompletionTokens != null) {
            params.put("max_completion_tokens", maxCompletionTokens);
        }
        if (additionalKwargs != null && !additionalKwargs.isEmpty()) {
            params.put("additional_kwargs", additionalKwargs);
        }
        return params;
    }
}
