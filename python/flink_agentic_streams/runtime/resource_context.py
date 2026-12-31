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
################################################################################
"""Runtime implementation of ResourceContext."""

from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING, List, cast

from typing_extensions import override

from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.plan.agent_plan import SKILLS_CONFIG
from flink_agentic_streams.plan.subagent_constants import TOOL_NAME_PREFIX
from flink_agentic_streams.runtime.skill.repository._materialize import (
    limits_from_config,
)
from flink_agentic_streams.runtime.skill.skill_manager import SkillManager

if TYPE_CHECKING:
    from flink_agentic_streams.api.resource import Resource
    from flink_agentic_streams.api.skills import Skills, SkillSourceSpec
    from flink_agentic_streams.api.tools.tool import Tool
    from flink_agentic_streams.runtime.resource_cache import ResourceCache


@dataclass(frozen=True)
class MCPDiscoveryResult:
    """Resources registered by one MCP server before scope-specific hooks apply."""

    tools: list[Resource]
    prompts: list[Resource]


class ResourceContextImpl(ResourceContext):
    """Concrete ResourceContext backed by AgentPlan.

    Creates the SkillManager lazily from the Skills config resource.
    ``get_skill_manager()`` is only visible to runtime-internal code
    (e.g., skill tools); it is NOT part of the public
    :class:`ResourceContext` interface.
    """

    def __init__(self, resource_cache: ResourceCache) -> None:
        """Initialize with the backing AgentPlan."""
        self._resource_cache = resource_cache
        self._mcp_resources: dict[str, MCPDiscoveryResult] = {}
        self._skill_manager: SkillManager | None = None
        self._skill_manager_initialized = False

    def register_mcp_resources(
        self, server_name: str, tools: list[Resource], prompts: list[Resource]
    ) -> None:
        """Share the registered instances before applying the caller's tool hooks."""
        self._mcp_resources[server_name] = MCPDiscoveryResult(tools, prompts)

    def get_mcp_resources(self, server_name: str) -> MCPDiscoveryResult:
        """Return the discovery result for this server in this scope."""
        result = self._mcp_resources.get(server_name)
        if result is None:
            msg = f"MCP server '{server_name}' has not been discovered"
            raise RuntimeError(msg)
        return result

    def get_resource(self, name: str, resource_type: ResourceType) -> Resource:
        """Get another resource declared in the same Agent."""
        return self._resource_cache.get_resource(name, resource_type)

    @override
    def get_subagent_tool(self, name: str) -> Tool:
        return self.get_resource(TOOL_NAME_PREFIX + name, ResourceType.TOOL)

    def generate_available_skills_prompt(self, *skill_names: str) -> str:
        """Generate the skill discovery prompt for the given skill names."""
        manager = self.get_skill_manager()
        if manager is None:
            return ""
        return manager.generate_discovery_prompt(*skill_names)

    def get_skill_dirs(self, *skill_names: str) -> List[str]:
        """Return absolute directory paths for the given skill names."""
        manager = self.get_skill_manager()
        if manager is None:
            return []
        return manager.get_skill_dirs(*skill_names)

    def resolve_skill_names_for_sources(
        self, sources: list[SkillSourceSpec]
    ) -> List[str]:
        """Resolve skill names from the given source specifications."""
        manager = self.get_skill_manager()
        if manager is None:
            return []
        return manager.get_skill_names_for_sources(sources)

    def get_skill_manager(self) -> SkillManager | None:
        """Get the SkillManager (runtime-internal only).

        NOT part of the public ResourceContext interface.
        """
        if not self._skill_manager_initialized:
            self._skill_manager = self._create_skill_manager()
            self._skill_manager_initialized = True
        return self._skill_manager

    def close(self) -> None:
        """Close the lazily-cached SkillManager, releasing materialized temp
        directories owned by its repositories. Called via
        ``ResourceCache.close()`` on operator close (including Flink failover
        when the JVM stays up). Idempotent.
        """
        self._mcp_resources.clear()
        if self._skill_manager is not None:
            try:
                self._skill_manager.close()
            finally:
                self._skill_manager = None
                self._skill_manager_initialized = False

    def _create_skill_manager(self) -> SkillManager | None:
        try:
            skills_config = cast(
                "Skills",
                self._resource_cache.get_resource(SKILLS_CONFIG, ResourceType.SKILLS),
            )
        except KeyError:
            return None
        adapter = self._resource_cache.get_java_resource_adapter()
        return SkillManager(
            skills_config,
            source_dirs=list(adapter.getMaterializedSkillSourceDirs())
            if adapter is not None
            else None,
            limits=limits_from_config(self._resource_cache.get_config()),
        )
