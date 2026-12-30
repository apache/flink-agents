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

package org.apache.flink.agenticstreams.api.chat.model;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;

import javax.annotation.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Abstraction of chat model connection.
 *
 * <p>Responsible for managing model service connection configurations, such as Service address, API
 * key, connection timeout, and authentication information. Model selection and defaults belong to
 * the setup, which supplies the model with each request.
 */
@Stable(since = ApiVersions.V1_0_0)
public abstract class BaseChatModelConnection extends Resource {

    public BaseChatModelConnection(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.CHAT_MODEL_CONNECTION;
    }

    /**
     * Whether this connection can apply the provider's native structured-output API to a request
     * built from these inputs, as a {@link NativeStructuredOutputSupport}.
     *
     * <p>Infeasibility is binding and no policy overrules it, so an override must decide it from
     * the same logic its own request builder uses to choose the native branch. Capability is
     * advisory, and belongs to the model supplied in the request parameters, or the model backing a
     * deployment rather than the deployment name. The setup resolves defaults before this query. A
     * connection that classifies by model name answers {@code FEASIBLE} for a name it does not
     * recognize. The default {@code INFEASIBLE} is correct only for a connection that translates no
     * schema at all.
     *
     * <p>An override's native branch carries the schema whenever this answer is not {@code
     * INFEASIBLE}. Capability only separates {@code FEASIBLE} from {@code NATIVE_RECOMMENDED} and
     * does not change the request; whether to pass a schema at all is the caller's strategy to
     * decide.
     *
     * <p>An answer other than {@code INFEASIBLE} does not promise the call succeeds: a connection
     * may still raise once its native branch applies the schema, for example on a conflicting
     * caller-supplied response format.
     *
     * <p>Null inputs are accepted without raising, and the parameters are read without being
     * consumed, so that the same map still builds the request the answer was about.
     *
     * @param outputSchema the schema the request would carry, or null for an unconstrained request
     * @param tools the tools the request would bind, may be null or empty for none
     * @param modelParams the parameters the request would be built from, may be null
     * @return the connection's support for applying {@code outputSchema} natively
     */
    @Experimental(since = ApiVersions.V1_0_0)
    protected NativeStructuredOutputSupport supportsNativeStructuredOutput(
            @Nullable Object outputSchema,
            @Nullable List<Tool> tools,
            @Nullable Map<String, Object> modelParams) {
        return NativeStructuredOutputSupport.INFEASIBLE;
    }

    /**
     * Process a chat request and return a chat response.
     *
     * @param messages the input chat messages
     * @param tools tool definitions to send to the model. When the setup runs in Python, these
     *     carry only metadata. Return tool calls in the response for the framework to execute.
     * @param modelParams the additional arguments passed to the model
     * @return the chat response containing model outputs
     */
    public abstract ChatResult chat(
            List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams);

    /**
     * Process a chat request that carries an output schema, and return a chat response.
     *
     * <p>{@code outputSchema} is framework-level execution metadata, kept off {@code modelParams}
     * so that it can never reach a provider SDK request as a generation parameter. It is either a
     * POJO {@link Class} or an {@link org.apache.flink.agenticstreams.api.agents.OutputSchema} (a
     * {@code RowTypeInfo} wrapper); the two cases are distinguished by the connection that consumes
     * it.
     *
     * <p>A schema must not be handed to a connection that has no native translation for it: this
     * default implementation rejects a non-null {@code outputSchema} rather than dropping it, so an
     * unconstrained response can never be mistaken for a schema-conforming one. A null {@code
     * outputSchema} delegates to {@link #chat(List, List, Map)}. A connection that does translate a
     * schema into a native provider parameter overrides this overload, and reports its support via
     * {@link #supportsNativeStructuredOutput(Object, List, Map)}. Such an override applies the
     * schema natively whenever that query would answer other than {@code INFEASIBLE}, whatever the
     * effective model's capability, since the caller has already decided to send it.
     *
     * <p>No connection translates an {@link
     * org.apache.flink.agenticstreams.api.agents.OutputSchema}, and so a {@code RowTypeInfo},
     * natively, and what follows differs by connection. One that overrides this overload applies
     * its native parameter only for a POJO {@link Class}, so it skips the {@code RowTypeInfo} and
     * leaves the request unchanged, and the caller keeps the prompt-engineering fallback. One that
     * does not override it rejects the {@code RowTypeInfo} through the default body above, which
     * refuses every non-null schema alike. The skip is a deliberate, permanent fallback rather than
     * a translation still to be written; the rejection is the separate case of a connection that
     * could otherwise only drop the schema silently.
     *
     * <p>An overriding connection renders a POJO with its provider SDK's own schema generator, and
     * a render failure is not reported here because those generators produce a schema for every
     * class they are handed. The asymmetry with the Python side is imposed by the vendor libraries
     * rather than chosen: Pydantic genuinely raises on a model it cannot express, and the Python
     * connections wrap that. A schema the SDK does render is sent as rendered even when it declares
     * no properties; whether such a document is usable is the receiving provider's to judge.
     *
     * <p>The ReAct prompt path renders through a different generator, Jackson, rather than through
     * any provider SDK, and a POJO Jackson cannot render is rejected there rather than reaching the
     * prompt. Because the two paths use different generators, that rejection says nothing about
     * what a connection does with the same POJO.
     *
     * @param messages the input chat messages
     * @param tools tool definitions to send to the model. When the setup runs in Python, these
     *     carry only metadata. Return tool calls in the response for the framework to execute.
     * @param modelParams the additional arguments passed to the model
     * @param outputSchema the schema the response should conform to, or null for an unconstrained
     *     response
     * @return the chat response containing model outputs
     * @throws UnsupportedOperationException if {@code outputSchema} is non-null and this connection
     *     has no native structured-output translation
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            @Nullable Object outputSchema) {
        if (outputSchema != null) {
            throw new UnsupportedOperationException(
                    getClass().getName()
                            + " has no native structured-output translation, so it cannot honor"
                            + " the given output schema. Override chat(List, List, Map, Object) to"
                            + " translate the schema natively, or pass no schema so the caller"
                            + " applies the prompt-engineering fallback.");
        }
        return chat(messages, tools, modelParams);
    }
}
