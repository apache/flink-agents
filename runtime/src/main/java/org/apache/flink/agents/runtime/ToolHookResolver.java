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

package org.apache.flink.agents.runtime;

import org.apache.flink.agents.api.hooks.HookBinding;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.hooks.ToolHookPoint;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.hooks.Hook;
import org.apache.flink.agents.plan.resource.python.PythonTool;
import org.apache.flink.agents.plan.subagent.SubagentConstants;
import org.apache.flink.agents.plan.tools.AsyncTool;
import org.apache.flink.agents.plan.tools.HookedTool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Resolves and caches tool hook chains for one resource scope. */
final class ToolHookResolver {
    private final ResourceCache cache;
    private final List<HookBinding> toolBindings;
    private final Map<String, Tool> toolViews = new HashMap<>();

    ToolHookResolver(ResourceCache cache, List<HookBinding> hookBindings) {
        this.cache = cache;
        this.toolBindings = new ArrayList<>();
        for (HookBinding binding : hookBindings) {
            if (binding.getTarget().targetType() != ResourceType.TOOL) {
                continue;
            }
            toolBindings.add(binding);
            String point = binding.getHookPoint();
            if (!ToolHookPoint.PRE_CALL.equals(point) && !ToolHookPoint.POST_CALL.equals(point)) {
                throw new IllegalArgumentException(
                        String.format(
                                "Unsupported tool hook point '%s' for '%s'",
                                point, binding.getTarget()));
            }
        }
    }

    void validateBindings() {
        Set<String> hooks = new LinkedHashSet<>();
        for (HookBinding binding : toolBindings) {
            for (String name : binding.getTarget().getNames()) {
                if (!cache.hasResource(name, ResourceType.TOOL)) {
                    throw new IllegalArgumentException("Unknown tool hook target: " + name);
                }
            }
            String mcpServerName = binding.getTarget().getMcpServer();
            if (mcpServerName != null
                    && !cache.hasResource(mcpServerName, ResourceType.MCP_SERVER)) {
                throw new IllegalArgumentException(
                        "Unknown MCP server for tool hooks: " + mcpServerName);
            }
            hooks.addAll(binding.getHooks());
        }
        for (String name : hooks) {
            try {
                Hook hook = (Hook) cache.getResource(name, ResourceType.HOOK);
                hook.validateForTool();
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Invalid tool hook '" + name + "': " + e.getMessage(), e);
            }
        }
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
        if (toolBindings.isEmpty() && !name.startsWith(SubagentConstants.TOOL_NAME_PREFIX)) {
            return resource;
        }
        Resource source = hookSource(name, resource);
        String mcpServerName = cache.mcpServerForTool(name);
        List<HookBinding> bindings = new ArrayList<>();
        for (HookBinding binding : toolBindings) {
            if (binding.getTarget().matches(name, mcpServerName)) {
                bindings.add(binding);
            }
        }
        if (bindings.isEmpty() && (source == resource || !(source instanceof HookedTool))) {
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
        for (HookBinding binding : bindings) {
            for (String hook : binding.getHooks()) {
                Hook hookResource = (Hook) cache.getResource(hook, ResourceType.HOOK);
                (ToolHookPoint.PRE_CALL.equals(binding.getHookPoint()) ? pre : post)
                        .add(hookResource.forTool());
            }
        }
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
