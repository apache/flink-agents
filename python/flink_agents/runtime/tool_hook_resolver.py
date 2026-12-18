################################################################################
#  Licensed to the Apache Software Foundation (ASF) under one
#  or more contributor license agreements.  See the NOTICE file
#  distributed with this work for additional information
#  regarding copyright ownership.  The ASF licenses this file
#  to you under the Apache License, Version 2.0 (the
#  "License"); you may not use this file except in compliance
#  with the License.  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
# limitations under the License.
#################################################################################
"""Resolve and cache tool hook chains for one resource scope."""

from __future__ import annotations

from typing import TYPE_CHECKING

from flink_agents.api.hooks import ToolHookPoint
from flink_agents.api.resource import ResourceType
from flink_agents.plan.tools.async_tool import AsyncTool
from flink_agents.plan.tools.hooked_tool import HookedTool
from flink_agents.runtime.tool_hooks import AsyncHookedTool

if TYPE_CHECKING:
    from flink_agents.api.hooks import HookBinding
    from flink_agents.api.resource import Resource
    from flink_agents.runtime.resource_cache import ResourceCache


class ToolHookResolver:
    """Combine inherited and local hooks without taking ownership of tools."""

    def __init__(self, cache: ResourceCache, hook_bindings: list[HookBinding]) -> None:
        """Index local bindings in declaration order."""
        self._cache = cache
        self._tool_bindings: dict[str, list[HookBinding]] = {}
        self._tool_views: dict[str, HookedTool] = {}
        for binding in hook_bindings:
            if binding.resource_type != ResourceType.TOOL:
                continue
            point = binding.hook_point
            if point not in (ToolHookPoint.PRE_CALL, ToolHookPoint.POST_CALL):
                msg = (
                    f"Unsupported tool hook point '{point}' for '{binding.target_name}'"
                )
                raise ValueError(msg)
            self._tool_bindings.setdefault(binding.target_name, []).append(binding)

    def validate_bindings(self) -> None:
        """Validate bound hooks without opening their target tools."""
        names: list[str] = []
        for target, bindings in self._tool_bindings.items():
            if not self._cache.has_resource(target, ResourceType.TOOL):
                msg = f"Unknown tool hook target: {target}"
                raise ValueError(msg)
            for binding in bindings:
                names.extend(binding.hooks)
        for name in dict.fromkeys(names):
            self._cache.get_resource(name, ResourceType.HOOK).validate_for_tool()

    def resolve(self, name: str) -> Resource:
        """Return the tool as seen from the calling scope."""
        if name in self._tool_views:
            return self._tool_views[name]
        tool = self._cache._get_resource(name, ResourceType.TOOL)
        bindings = self._tool_bindings.get(name)
        if not bindings:
            return tool

        if isinstance(tool, HookedTool):
            delegate = tool.delegate
            pre, post = list(tool._pre), list(tool._post)
        else:
            delegate = tool
            pre, post = [], []
        for binding in bindings:
            chain = pre if binding.hook_point == ToolHookPoint.PRE_CALL else post
            for hook_name in binding.hooks:
                hook = self._cache.get_resource(hook_name, ResourceType.HOOK)
                chain.append(hook.for_tool(delegate))

        cls = AsyncHookedTool if isinstance(delegate, AsyncTool) else HookedTool
        view = cls(delegate, tuple(pre), tuple(post))
        self._tool_views[name] = view
        return view

    def invalidate(self, name: str) -> None:
        """Discard the view when a tool is replaced."""
        self._tool_views.pop(name, None)

    def clear(self) -> None:
        """Release references to all views in this scope."""
        self._tool_views.clear()
