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

from flink_agentic_streams.api.hooks import ToolHookPoint
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.plan.tools.async_tool import AsyncTool
from flink_agentic_streams.plan.tools.hooked_tool import HookedTool
from flink_agentic_streams.runtime.hook_resolver import HookResolver
from flink_agentic_streams.runtime.tool_hooks import AsyncHookedTool

if TYPE_CHECKING:
    from flink_agentic_streams.api.hooks import HookBinding, HookTarget
    from flink_agentic_streams.api.resource import Resource
    from flink_agentic_streams.plan.hook import Hook
    from flink_agentic_streams.runtime.resource_cache import ResourceCache


class ToolHookResolver(HookResolver):
    """Combine inherited and local hooks without taking ownership of tools."""

    def __init__(self, cache: ResourceCache, hook_bindings: list[HookBinding]) -> None:
        """Keep local bindings in declaration order."""
        super().__init__(
            cache,
            hook_bindings,
            ResourceType.TOOL,
            {ToolHookPoint.PRE_CALL, ToolHookPoint.POST_CALL},
        )
        self._tool_views: dict[str, HookedTool] = {}

    def _validate_target(self, target: HookTarget) -> None:
        super()._validate_target(target)
        mcp_server_name = target.mcp_server
        if mcp_server_name is not None and not self._cache.has_resource(
            mcp_server_name, ResourceType.MCP_SERVER
        ):
            msg = f"Unknown MCP server for tool hooks: {mcp_server_name}"
            raise ValueError(msg)

    def _validate_hook(self, hook: Hook) -> None:
        hook.validate_for_tool()

    def resolve(self, name: str) -> Resource:
        """Return the tool as seen from the calling scope."""
        if name in self._tool_views:
            return self._tool_views[name]
        tool = self._cache._get_resource(name, ResourceType.TOOL)
        if not self._bindings:
            return tool
        mcp_server_name = self._cache._mcp_server_for_tool(name)
        bindings = [
            binding
            for binding in self._bindings
            if binding.target._matches(name, mcp_server_name)
        ]
        if not bindings:
            return tool

        if isinstance(tool, HookedTool):
            delegate = tool.delegate
            pre, post = list(tool._pre), list(tool._post)
        else:
            delegate = tool
            pre, post = [], []
        for point, _, hook in self._resolve_hooks(bindings):
            chain = pre if point == ToolHookPoint.PRE_CALL else post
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
