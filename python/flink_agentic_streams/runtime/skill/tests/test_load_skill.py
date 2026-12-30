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
"""Tests for LoadSkillTool."""

from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.skills import LOAD_SKILL_TOOL, Skills, SkillSourceSpec
from flink_agentic_streams.api.tools import ToolResponse
from flink_agentic_streams.api.trace import ToolExecutionMetadataKeys
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.runtime.resource_cache import ResourceCache
from flink_agentic_streams.runtime.skill.skill_tools import LoadSkillTool

skills_dir = Path(__file__).parent / "resources" / "skills"


def _cache_for(agent: Agent) -> ResourceCache:
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    return ResourceCache(plan.resource_providers, plan.config)


@pytest.fixture
def tool() -> Iterator[LoadSkillTool]:
    """Open the built-in tool without opening a chat model first."""
    skills = Skills.from_local_dir(str(skills_dir))
    agent = Agent().add_resource("local", ResourceType.SKILLS, skills)
    with closing(_cache_for(agent)) as cache:
        tool = cache.get_resource(LOAD_SKILL_TOOL, ResourceType.TOOL)
        assert isinstance(tool, LoadSkillTool)
        yield tool


class TestLoadSkillTool:
    """Tests for LoadSkillTool."""

    def test_worker_can_call_load_skill_directly_after_lookup(
        self, tool: LoadSkillTool
    ) -> None:
        with ThreadPoolExecutor(max_workers=1) as worker:
            result = worker.submit(tool.call, name="github").result(timeout=5)
        assert isinstance(result, str)
        assert "# Skill: github" in result

    def test_opening_load_skill_reports_invalid_source_without_credentials(
        self,
    ) -> None:
        url = "https://user:password@example.com/skills.zip?token=secret#part"
        skills = Skills(sources=[SkillSourceSpec(scheme="url", params={"url": url})])
        agent = Agent().add_resource("remote", ResourceType.SKILLS, skills)
        with closing(_cache_for(agent)) as cache, pytest.raises(RuntimeError) as exc:
            cache.get_resource(LOAD_SKILL_TOOL, ResourceType.TOOL)
        assert (
            str(exc.value)
            == "Failed to load skills from url:https://example.com/skills.zip"
        )

    # -- load SKILL.md content -----------------------------------------------

    def test_load_skill_default_path(self, tool: LoadSkillTool) -> None:
        """Default path (SKILL.md) returns the skill content with base path and file list."""
        result = tool.call(name="nano-banana-pro")
        assert "<skill_content" in result
        # Base directory is included.
        expected_dir = str((skills_dir / "nano-banana-pro").resolve())
        assert f"Base directory for this skill: {expected_dir}" in result
        # Absolute paths to resources are listed.
        assert "<skill_files>" in result
        assert f"{expected_dir}/scripts/generate_image.py" in result

    def test_load_skill_explicit_skill_md(self, tool: LoadSkillTool) -> None:
        """Explicitly passing path='SKILL.md' returns the same content."""
        result = tool.call(name="github", path="SKILL.md")
        assert "gh" in result

    def test_load_skill_path_none(self, tool: LoadSkillTool) -> None:
        """path=None returns the skill content."""
        result = tool.call(name="github", path=None)
        assert "gh" in result

    # -- load specific resource ----------------------------------------------

    def test_load_resource(self, tool: LoadSkillTool) -> None:
        """Loading a specific resource returns its content."""
        result = tool.call(name="nano-banana-pro", path="scripts/generate_image.py")
        assert "get_api_key" in result

    def test_load_resource_not_found(self, tool: LoadSkillTool) -> None:
        """Loading a nonexistent resource returns an error with available list."""
        result = tool.call(name="nano-banana-pro", path="nonexistent.txt")
        assert isinstance(result, ToolResponse)
        assert result.is_error()
        assert "not found" in result.error_message.lower()
        assert "scripts/generate_image.py" in result.error_message

    def test_execution_metadata_describes_requested_resource(
        self, tool: LoadSkillTool
    ) -> None:
        """Execution metadata identifies the explicitly requested skill resource."""
        metadata = tool.get_tool_execution_metadata(
            {"name": "github", "path": "README.md"}
        )
        assert metadata[ToolExecutionMetadataKeys.SKILL_NAME] == "github"
        assert metadata[ToolExecutionMetadataKeys.SKILL_REGISTERED] is True
        assert metadata[ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH] == "README.md"

    def test_execution_metadata_normalizes_omitted_path(
        self, tool: LoadSkillTool
    ) -> None:
        metadata = tool.get_tool_execution_metadata({"name": "github"})
        assert metadata[ToolExecutionMetadataKeys.SKILL_NAME] == "github"
        assert metadata[ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH] == "SKILL.md"

    def test_execution_metadata_normalizes_explicit_none_path(
        self, tool: LoadSkillTool
    ) -> None:
        metadata = tool.get_tool_execution_metadata({"name": "github", "path": None})
        assert metadata[ToolExecutionMetadataKeys.SKILL_NAME] == "github"
        assert metadata[ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH] == "SKILL.md"

    # -- skill not found -----------------------------------------------------

    def test_skill_not_found(self, tool: LoadSkillTool) -> None:
        """A nonexistent skill returns an error listing available skills."""
        result = tool.call(name="nonexistent-skill")
        assert isinstance(result, ToolResponse)
        assert result.is_error()
        assert "not found" in result.error_message.lower()
        assert "github" in result.error_message
        assert "nano-banana-pro" in result.error_message

    def test_execution_metadata_marks_unknown_skill_as_unregistered(
        self, tool: LoadSkillTool
    ) -> None:
        metadata = tool.get_tool_execution_metadata({"name": "nonexistent-skill"})
        assert metadata[ToolExecutionMetadataKeys.SKILL_NAME] == "nonexistent-skill"
        assert metadata[ToolExecutionMetadataKeys.SKILL_REGISTERED] is False

    # -- no skill manager ----------------------------------------------------

    def test_no_skill_manager(self) -> None:
        """When no SkillManager is available, return error message."""
        agent = Agent().add_resource(
            LOAD_SKILL_TOOL,
            ResourceType.TOOL,
            ResourceDescriptor(clazz=ResourceName.Tool.LOAD_SKILL),
        )
        with closing(_cache_for(agent)) as cache:
            tool = cache.get_resource(LOAD_SKILL_TOOL, ResourceType.TOOL)
            assert isinstance(tool, LoadSkillTool)
            result = tool.call(name="github")
        assert isinstance(result, ToolResponse)
        assert result.is_error()
        assert "not available" in result.error_message

    # -- positional args -----------------------------------------------------

    def test_call_with_positional_args(self, tool: LoadSkillTool) -> None:
        """call() should accept positional arg for skill name."""
        result = tool.call("github")
        assert "gh" in result
