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

package org.apache.flink.agenticstreams.runtime.subagent;

import org.apache.flink.agenticstreams.api.context.AsyncFuture;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.plan.subagent.SubagentConstants;
import org.apache.flink.agenticstreams.plan.tools.AsyncTool;
import org.apache.flink.agenticstreams.plan.tools.ToolCallContext;
import org.apache.flink.agenticstreams.plan.utils.ToolResultUtils;
import org.apache.flink.agenticstreams.runtime.context.AsyncFutureImpl;

import java.util.HashMap;
import java.util.Map;

import static org.apache.flink.util.Preconditions.checkState;

/** Executable view of a subagent, using the setup's own durable execution boundary. */
public class SubagentTool extends Tool implements AsyncTool {
    private final String agentName;
    private final SubagentSetup setup;

    public static SubagentTool of(
            String subagentName, Resource resource, ResourceContext resourceContext) {
        // Cross-language bridge handles do not expose a callable setup and schema here.
        checkState(
                resource instanceof SubagentSetup,
                "Sub-agent %s must resolve to a SubagentSetup, but was %s.",
                subagentName,
                resource == null ? "null" : resource.getClass().getName());
        SubagentSetup setup = (SubagentSetup) resource;
        checkState(
                setup.getInputSchema() != null,
                "Sub-agent %s declares neither an input schema nor an input type, so there are"
                        + " no arguments for the model to build a call from.",
                subagentName);
        return new SubagentTool(subagentName, setup, resourceContext);
    }

    public SubagentTool(String agentName, SubagentSetup setup, ResourceContext resourceContext) {
        super(
                new ToolMetadata(
                        SubagentConstants.TOOL_NAME_PREFIX + agentName,
                        effectiveDescription(agentName, setup.getDescription()),
                        setup.getInputSchema()));
        this.agentName = agentName;
        this.setup = setup;
        this.resourceContext = resourceContext;
    }

    @Override
    public AsyncFuture<ToolResponse> callAsync(
            RunnerContext ctx, ToolParameters parameters, ToolCallContext callContext)
            throws Exception {
        Map<String, Object> input = new HashMap<>();
        for (String name : parameters.getParameterNames()) {
            input.put(name, parameters.getParameter(name));
        }
        // Resolving the tool view binds metrics to this wrapper; the setup executes the call.
        setup.setMetricGroup(ctx.getActionMetricGroup());
        callContext.started();
        var handle = setup.submit(ctx, input);
        callContext.onCancel(handle::cancel);
        return AsyncFutureImpl.map(
                ctx,
                handle,
                result -> {
                    try {
                        if (!result.isSuccess()) {
                            throw result.getException();
                        }
                        return ToolResponse.text(
                                ToolResultUtils.toChatMessageContent(
                                        ToolResultUtils.normalizeAgentResult(
                                                result.getResult(), setup.getResultType())));
                    } catch (StackOverflowError error) {
                        throw new IllegalArgumentException(
                                "Sub-agent result is cyclic or too deeply nested to normalize as JSON");
                    } finally {
                        callContext.finished();
                    }
                });
    }

    /**
     * Falls back to a generic delegation description, so an undescribed sub-agent stays usable.
     * Every description ends with the sub-agent marker, which replaces a separate listing message:
     * the model learns that the callable is a delegation from the description alone.
     */
    private static String effectiveDescription(String agentName, String description) {
        String effective =
                description == null || description.isBlank()
                        ? "Delegate a standalone task to sub-agent " + agentName
                        : description;
        return effective + " This is subagent.";
    }

    /**
     * Sub-agents are declared to the model as plain functions: the model builds the call the same
     * way it builds a tool call, and only the executing side tells them apart.
     */
    @Override
    public ToolType getToolType() {
        return ToolType.FUNCTION;
    }

    @Override
    public ToolResponse call(ToolParameters parameters) {
        throw new UnsupportedOperationException("Use SubagentTool.callAsync with a RunnerContext.");
    }
}
