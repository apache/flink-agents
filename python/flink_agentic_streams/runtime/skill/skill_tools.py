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
"""Built-in tools for skill loading."""

from __future__ import annotations

import logging
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from collections.abc import Mapping

    from flink_agentic_streams.runtime.skill.skill_manager import SkillManager

from pydantic import BaseModel, Field
from typing_extensions import override

from flink_agentic_streams.api.tools import ToolExecutionMetadataProvider, ToolResponse
from flink_agentic_streams.api.tools._argument_binding import _BoundToolArguments
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agentic_streams.api.trace import ToolExecutionMetadataKeys

logger = logging.getLogger(__name__)

_DEFAULT_SKILL_RESOURCE_PATH = "SKILL.md"


def _normalize_skill_resource_path(path: Any, *, missing: bool = False) -> str:
    """Resolve a skill resource path the same way ``call()`` loads it."""
    if missing or path is None:
        return _DEFAULT_SKILL_RESOURCE_PATH
    return str(path)


class LoadSkillArgs(BaseModel):
    """Arguments for LoadSkillTool."""

    name: str = Field(
        ..., description="The name of the skill to load (e.g., 'pdf-processing')."
    )
    path: str | None = Field(
        default="SKILL.md",
        description=(
            "Optional path to a specific resource within the skill. "
            "If not provided, returns the full SKILL.md content."
        ),
    )


class LoadSkillTool(Tool, ToolExecutionMetadataProvider):
    """Tool for loading skill content and resources.

    Accesses the SkillManager through the runtime ResourceContext
    (not the public ResourceContext interface).
    """

    def __init__(self, **kwargs: Any) -> None:
        """Initialize the load skill tool."""
        super().__init__(
            metadata=ToolMetadata(
                name="load_skill",
                description=(
                    "Load a skill's content or a specific resource. "
                    "Use this to access skill instructions and resources. "
                ),
                args_schema=LoadSkillArgs,
            ),
            **kwargs,
        )

    @override
    def open(self) -> None:
        """Resolve skills on the action thread before a worker can call this tool."""
        self._get_skill_manager()

    @classmethod
    def tool_type(cls) -> ToolType:
        """Return tool type of class."""
        return ToolType.FUNCTION

    def get_tool_execution_metadata(
        self, parameters: Mapping[str, Any]
    ) -> Mapping[str, Any]:
        """Describe the requested skill resource for execution tracing."""
        metadata = {}
        if "name" in parameters:
            skill_name = str(parameters["name"])
            metadata[ToolExecutionMetadataKeys.SKILL_NAME] = skill_name
            metadata[ToolExecutionMetadataKeys.SKILL_REGISTERED] = (
                self._is_registered_skill(skill_name)
            )
        metadata[ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH] = (
            _normalize_skill_resource_path(
                parameters.get("path"), missing="path" not in parameters
            )
        )
        return metadata

    @override
    def _bind_arguments(
        self, args: tuple, kwargs: Mapping[str, Any]
    ) -> _BoundToolArguments:
        return _BoundToolArguments.single("name", args, kwargs)

    def call(self, *args: Any, **kwargs: Any) -> str | ToolResponse:
        """Call the tool to load a skill."""
        if args:
            kwargs = self._bind_arguments(args, kwargs).arguments
        parsed_args = LoadSkillArgs(**kwargs)

        skill_name = parsed_args.name
        resource_path = _normalize_skill_resource_path(parsed_args.path)
        logger.debug(f"Loading skill resource {resource_path} for {skill_name}.")

        try:
            manager = self._get_skill_manager()
        except Exception as e:
            logger.warning("Failed to initialize skill manager", exc_info=True)
            return ToolResponse.error(f"Failed to initialize skill manager: {e}")
        if manager is None:
            return ToolResponse.error(
                "Skill manager not available. No skills have been registered."
            )

        try:
            skill = manager.get_skill(skill_name)
        except ValueError:
            available = manager.get_all_skill_names()
            available_str = (
                ", ".join(available) if available else "No skills available."
            )
            return ToolResponse.error(
                f"Skill '{skill_name}' not found. Available skills: {available_str}"
            )

        if resource_path is None or resource_path == "SKILL.md":
            skill_dir = manager.get_skill_dir(skill_name)
            if skill_dir is not None:
                file_lines = [
                    f"<file>{skill_dir / rel}</file>"
                    for rel in sorted(skill.get_resource_paths())
                ]
                files_section = "\n".join(file_lines) if file_lines else ""
                return (
                    f'<skill_content name="{skill_name}">\n'
                    f"# Skill: {skill_name}\n\n"
                    f"{skill.content.strip()}\n\n"
                    f"Base directory for this skill: {skill_dir}\n"
                    f"Relative paths in this skill are relative to this base directory.\n"
                    f"<skill_files>\n"
                    f"{files_section}\n"
                    f"</skill_files>\n"
                    f"</skill_content>"
                )
            return skill.content

        content = skill.get_resource(resource_path)
        if content is None:
            available = sorted(skill.get_resource_paths())
            return ToolResponse.error(
                f"Resource '{resource_path}' not found in skill '{skill_name}', Available resources: {available}"
            )
        return content

    def _is_registered_skill(self, skill_name: str) -> bool:
        try:
            manager = self._get_skill_manager()
            return manager is not None and skill_name in manager.get_all_skill_names()
        except Exception:
            return False

    def _get_skill_manager(self) -> SkillManager | None:
        from flink_agentic_streams.runtime.resource_context import ResourceContextImpl

        ctx = self.resource_context
        if isinstance(ctx, ResourceContextImpl):
            return ctx.get_skill_manager()
        return None
