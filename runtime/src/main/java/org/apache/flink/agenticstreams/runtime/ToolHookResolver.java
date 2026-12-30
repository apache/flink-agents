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

package org.apache.flink.agenticstreams.runtime;

import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.plan.resource.python.PythonTool;
import org.apache.flink.agenticstreams.plan.subagent.SubagentConstants;
import org.apache.flink.agenticstreams.plan.tools.AsyncTool;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Resolves and caches tool hook chains for one resource scope. */
final class ToolHookResolver extends HookResolver {
    private final Map<String, Tool> toolViews = new HashMap<>();

    ToolHookResolver(ResourceCache cache, List<HookBinding> hookBindings) {
        super(
                cache,
                hookBindings,
                ResourceType.TOOL,
                Set.of(ToolHookPoint.PRE_CALL, ToolHookPoint.POST_CALL));
    }

    @Override
    protected void validateTarget(HookTarget target) {
        super.validateTarget(target);
        String mcpServerName = target.getMcpServer();
        if (mcpServerName != null && !cache.hasResource(mcpServerName, ResourceType.MCP_SERVER)) {
            throw new IllegalArgumentException(
                    "Unknown MCP server for tool hooks: " + mcpServerName);
        }
    }

    @Override
    protected void validateHook(Hook hook) {
        hook.validateForTool();
    }

    Resource resolve(String name) throws Exception {
        Tool view = toolViews.get(name);
        if (view != null) {
            return view;
        }
        Resource resource = cache.resolveResource(name, ResourceType.TOOL);
        if (resource instanceof PythonTool) {
            // Custom Python tools expose only metadata here. Python runs their hooks.
            return resource;
        }
        if (bindings.isEmpty() && !name.startsWith(SubagentConstants.TOOL_NAME_PREFIX)) {
            return resource;
        }
        Resource source = hookSource(name, resource);
        String mcpServerName = cache.mcpServerForTool(name);
        List<HookBinding> matches = new ArrayList<>();
        for (HookBinding binding : bindings) {
            if (binding.getTarget().matches(name, mcpServerName)) {
                matches.add(binding);
            }
        }
        if (matches.isEmpty() && (source == resource || !(source instanceof HookedTool))) {
            return resource;
        }
        Tool delegate = (Tool) resource;
        List<UnaryOperator<ToolHookContext>> pre = new ArrayList<>();
        List<UnaryOperator<ToolHookContext>> post = new ArrayList<>();
        if (source instanceof HookedTool) {
            HookedTool inherited = (HookedTool) source;
            pre.addAll(inherited.getPreHooks());
            post.addAll(inherited.getPostHooks());
            if (delegate == source) {
                delegate = inherited.getDelegate();
            }
        }
        forEachHook(
                matches,
                (point, hookName, hook) ->
                        (ToolHookPoint.PRE_CALL.equals(point) ? pre : post).add(hook.forTool()));
        view =
                delegate instanceof AsyncTool
                        ? new AsyncHookedTool(delegate, pre, post)
                        : new HookedTool(delegate, pre, post);
        toolViews.put(name, view);
        return view;
    }

    private Resource hookSource(String name, Resource resource) throws Exception {
        ResourceCache parent = cache.getParent();
        if (parent == null || !name.startsWith(SubagentConstants.TOOL_NAME_PREFIX)) {
            return resource;
        }
        // An inherited subagent keeps the child's resource context. Only its hooks come
        // from the parent's tool.
        String agentName = name.substring(SubagentConstants.TOOL_NAME_PREFIX.length());
        return cache.hasLocalResource(agentName, ResourceType.AGENT)
                ? resource
                : parent.getResource(name, ResourceType.TOOL);
    }

    void invalidate(String name) {
        toolViews.remove(name);
    }

    void clear() {
        toolViews.clear();
    }
}
