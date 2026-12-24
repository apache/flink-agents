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
from flink_agents.runtime.hook_resolver import HookResolver
from flink_agents.runtime.tool_hooks import AsyncHookedTool

if TYPE_CHECKING:
    from flink_agents.api.hooks import HookBinding, HookTarget
    from flink_agents.api.resource import Resource
    from flink_agents.plan.hook import Hook
    from flink_agents.runtime.resource_cache import ResourceCache


class ToolHookResolver(HookResolver):
    """Combine inherited and local hooks without taking ownership of tools."""

    def __init__(self, cache: ResourceCache, hook_bindings: list[HookBinding]) -> None:
        """Select tool hooks for this scope."""
        super().__init__(
            cache,
            hook_bindings,
            ResourceType.TOOL,
            {ToolHookPoint.PRE_CALL, ToolHookPoint.POST_CALL},
        )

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

    def _create_view(self, name: str, resource: Resource) -> Resource:
        if not self._bindings:
            return resource
        mcp_server_name = self._cache._mcp_server_for_tool(name)
        matches = [
            b for b in self._bindings if b.target._matches(name, mcp_server_name)
        ]
        if not matches:
            return resource

        if isinstance(resource, HookedTool):
            delegate = resource.delegate
            pre, post = list(resource._pre), list(resource._post)
        else:
            delegate = resource
            pre, post = [], []
        for point, hook in self._resolve_hooks(matches):
            chain = pre if point == ToolHookPoint.PRE_CALL else post
            chain.append(hook.for_tool(delegate))

        cls = AsyncHookedTool if isinstance(delegate, AsyncTool) else HookedTool
        return cls(delegate, tuple(pre), tuple(post))
