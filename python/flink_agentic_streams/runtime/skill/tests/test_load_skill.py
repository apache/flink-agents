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

from pathlib import Path
from unittest.mock import MagicMock

import pytest

from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.skills import Skills, SkillSourceSpec
from flink_agentic_streams.api.tools import ToolResponse
from flink_agentic_streams.api.trace import ToolExecutionMetadataKeys
from flink_agentic_streams.plan.agent_plan import SKILLS_CONFIG
from flink_agentic_streams.runtime.resource_cache import ResourceCache
from flink_agentic_streams.runtime.skill.skill_manager import SkillManager
from flink_agentic_streams.runtime.skill.skill_tools import LoadSkillTool
from flink_agentic_streams.runtime.skill.tests.utils import default_limits

base_dir = Path(__file__).parent
skills_dir = base_dir / "resources" / "skills"


@pytest.fixture
def manager() -> SkillManager:
    """SkillManager loaded with test skills."""
    return SkillManager(Skills.from_local_dir(str(skills_dir)), limits=default_limits())


@pytest.fixture
def tool(manager: SkillManager) -> LoadSkillTool:
    """LoadSkillTool wired to a real SkillManager."""
    from flink_agentic_streams.runtime.resource_context import ResourceContextImpl

    runtime_ctx = MagicMock(spec=ResourceContextImpl)
    runtime_ctx.get_skill_manager.return_value = manager
    return LoadSkillTool(resource_context=runtime_ctx)


class TestLoadSkillTool:
    """Tests for LoadSkillTool.call."""

    @pytest.mark.parametrize(
        ("config", "source"),
        [
            (Skills.from_classpath("missing"), "classpath:missing"),
            (
                Skills(
                    sources=[
                        SkillSourceSpec(
                            scheme="url",
                            params={
                                "url": "https://user:password@example.com/skills.zip?token=secret#part"
                            },
                        )
                    ]
                ),
                "url:https://example.com/skills.zip",
            ),
        ],
    )
    def test_initialization_errors_return_responses_on_repeated_calls(
        self, config: Skills, source: str, caplog: pytest.LogCaptureFixture
    ) -> None:
        cache = ResourceCache({})
        cache._cache[ResourceType.SKILLS] = {SKILLS_CONFIG: config}
        tool = LoadSkillTool(resource_context=cache.get_resource_context())
        try:
            for _ in range(2):
                response = tool.call(name="demo")
                assert isinstance(response, ToolResponse)
                assert response.is_error()
                assert response.error_message == (
                    f"Failed to initialize skill manager: Failed to load skills from {source}"
                )
            failures = [
                record
                for record in caplog.records
                if record.getMessage() == "Failed to initialize skill manager"
            ]
            assert len(failures) == 2
            assert all(record.exc_info[1].__cause__ is not None for record in failures)
        finally:
            cache.close()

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
        mock_ctx = MagicMock(spec=ResourceContext)
        tool = LoadSkillTool(resource_context=mock_ctx)
        result = tool.call(name="github")
        assert isinstance(result, ToolResponse)
        assert result.is_error()
        assert "not available" in result.error_message

    # -- positional args -----------------------------------------------------

    def test_call_with_positional_args(self, tool: LoadSkillTool) -> None:
        """call() should accept positional arg for skill name."""
        result = tool.call("github")
        assert "gh" in result
