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
"""Unit tests for Agent Skill components."""

from pathlib import Path

import pytest

from flink_agentic_streams.runtime.skill.skill_parser import (
    MarkdownSkillParser,
    SkillParser,
)

base_dir = Path(__file__).parent


class TestMarkdownSkillParser:
    """Tests for MarkdownSkillParser class."""

    def test_parse_with_frontmatter(self) -> None:
        """Test parsing markdown with frontmatter."""
        markdown = """---
name: my-skill
description: A test skill
---
# My Skill

This is the skill content.
"""
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata["name"] == "my-skill"
        assert parsed.metadata["description"] == "A test skill"
        assert parsed.content == "# My Skill\n\nThis is the skill content.\n"

    def test_parse_without_frontmatter(self) -> None:
        """Test parsing markdown without frontmatter."""
        markdown = "# My Skill\n\nThis is just markdown."
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata == {}
        assert markdown in parsed.content

    def test_parse_empty(self) -> None:
        """Test parsing empty content."""
        parsed = MarkdownSkillParser.parse("")
        assert parsed.metadata == {}
        assert parsed.content == ""

    def test_parse_with_optional_fields(self) -> None:
        """Test parsing with optional frontmatter fields."""
        markdown = """---
name: pdf-processing
description: PDF skill
license: Apache-2.0
compatibility: Requires python3
metadata:
  author: example-org
  version: "1.0"
allowed-tools: Bash(git:*) Read
---
Content here.
"""
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata["name"] == "pdf-processing"
        assert parsed.metadata["license"] == "Apache-2.0"
        assert parsed.metadata["compatibility"] == "Requires python3"
        assert parsed.metadata["metadata"] == {
            "author": "example-org",
            "version": "1.0",
        }
        assert parsed.metadata["allowed-tools"] == "Bash(git:*) Read"
        assert parsed.content == "Content here.\n"

    def test_parse_quoted_values(self) -> None:
        """Test parsing quoted YAML values."""
        markdown = """---
name: test
description: "A description with: colons"
---
Content
"""
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata["description"] == "A description with: colons"

    def test_parse_skill(self) -> None:
        with Path.open(base_dir / "resources" / "skills" / "github" / "SKILL.md") as f:
            markdown = f.read()
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata["name"] == "github"
        assert (
            parsed.metadata["description"]
            == "Interact with GitHub using the `gh` CLI. Use `gh issue`, "
            "`gh pr`, `gh run`, and `gh api` for issues, PRs, CI runs, "
            "and advanced queries."
        )

    def test_parse_frontmatter_with_inline_triple_dash_unquoted(self) -> None:
        """Unquoted --- inside a frontmatter value must not close frontmatter."""
        markdown = (
            "---\n"
            "name: markdown-helper\n"
            "description: Use --- to insert a horizontal rule\n"
            "---\n"
            "# Body\n"
        )
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata == {
            "name": "markdown-helper",
            "description": "Use --- to insert a horizontal rule",
        }
        assert parsed.content == "# Body\n"

    def test_parse_frontmatter_with_inline_triple_dash_quoted(self) -> None:
        """Quoted --- inside a frontmatter value must not trigger YAML syntax errors."""
        markdown = (
            "---\n"
            "name: markdown-helper\n"
            'description: "Split sections with --- delimiters"\n'
            "---\n"
            "# Body\n"
        )
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata["description"] == "Split sections with --- delimiters"
        assert parsed.content == "# Body\n"

    def test_parse_frontmatter_ignores_indented_and_prefixed_dashes(self) -> None:
        """Closing delimiter must be a standalone unindented --- line."""
        markdown = (
            "---\n"
            "name: dash-skill\n"
            "description: |\n"
            "  First section\n"
            "  ---\n"
            "  ----\n"
            'note: "line1\n'
            "---extra\n"
            'line3"\n'
            "---\n"
            "# Section 1\n"
            "\n"
            "---\n"
            "\n"
            "# Section 2\n"
        )
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata["name"] == "dash-skill"
        assert parsed.metadata["description"] == "First section\n---\n----\n"
        assert parsed.metadata["note"] == "line1 ---extra line3"
        assert parsed.content == "# Section 1\n\n---\n\n# Section 2\n"

    def test_parse_empty_frontmatter_with_body_horizontal_rule(self) -> None:
        """Empty frontmatter must stop at the immediate closing --- line."""
        markdown = "---\n---\n# Section 1\n---\n# Section 2\n"
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata == {}
        assert parsed.content == "# Section 1\n---\n# Section 2\n"

    def test_parse_crlf_and_preserves_first_line_indentation(self) -> None:
        """CRLF delimiters work and indentation on the first body line is preserved."""
        markdown = (
            "---\r\n"
            "name: code-skill\r\n"
            "description: Shows indented code\r\n"
            "---\r\n"
            "\r\n"
            "    indented code\r\n"
        )
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata["name"] == "code-skill"
        assert parsed.content == "    indented code\r\n"

    def test_parse_comment_only_frontmatter_returns_empty_metadata(self) -> None:
        """Comment-only frontmatter resolves to an empty dict rather than None."""
        markdown = "---\n# just a comment\n---\n# Body\n"
        parsed = MarkdownSkillParser.parse(markdown)
        assert parsed.metadata == {}
        assert parsed.content == "# Body\n"

    @pytest.mark.parametrize(
        "frontmatter",
        ["- item1\n- item2", "just a scalar", "42"],
    )
    def test_parse_non_mapping_frontmatter_raises_value_error(
        self, frontmatter: str
    ) -> None:
        """Non-mapping YAML frontmatter raises ValueError."""
        markdown = f"---\n{frontmatter}\n---\n# Body\n"
        with pytest.raises(ValueError, match="YAML mapping"):
            MarkdownSkillParser.parse(markdown)


class TestSkillParser:
    """Tests for SkillParser class."""

    def test_parse_skill(self) -> None:
        """Test parsing a complete skill."""
        skill_md = """---
name: my-skill
description: A test skill
license: Apache-2.0
---
# My Skill

Instructions here.
"""
        skill = SkillParser.parse_skill(skill_md)

        assert skill.name == "my-skill"
        assert skill.description == "A test skill"
        assert skill.license == "Apache-2.0"
        assert "Instructions here" in skill.content

    def test_parse_skill_missing_name(self) -> None:
        """Test parsing skill without name."""
        skill_md = """---
description: A test skill
---
Content
"""
        with pytest.raises(ValueError):
            SkillParser.parse_skill(skill_md)

    def test_parse_skill_missing_description(self) -> None:
        """Test parsing skill without description."""
        skill_md = """---
name: test
---
Content
"""
        with pytest.raises(ValueError):
            SkillParser.parse_skill(skill_md)

    def test_parse_skill_missing_frontmatter(self) -> None:
        skill_md = "# My Skill\n\nThis is just markdown."
        with pytest.raises(ValueError):
            SkillParser.parse_skill(skill_md)

    def test_parse_skill_missing_content(self) -> None:
        skill_md = """---
name: my-skill
description: A test skill
license: Apache-2.0
---
"""
        with pytest.raises(ValueError):
            SkillParser.parse_skill(skill_md)

    def test_parse_skill_with_triple_dash_in_description(self) -> None:
        """Skill description containing --- must not truncate metadata or corrupt body."""
        skill_md = (
            "---\n"
            "name: markdown-helper\n"
            "description: Use --- to insert a horizontal rule\n"
            "---\n"
            "# Markdown Helper\n"
        )
        skill = SkillParser.parse_skill(skill_md)
        assert skill.name == "markdown-helper"
        assert skill.description == "Use --- to insert a horizontal rule"
        assert skill.content == "# Markdown Helper\n"

    @pytest.mark.parametrize(
        "frontmatter",
        ["# just a comment", "- item1\n- item2", "just a scalar"],
    )
    def test_parse_skill_comment_or_non_mapping_frontmatter_raises_value_error(
        self, frontmatter: str
    ) -> None:
        """Comment-only or non-mapping frontmatter raises ValueError, not AttributeError."""
        skill_md = f"---\n{frontmatter}\n---\n# Body\n"
        with pytest.raises(ValueError):
            SkillParser.parse_skill(skill_md)

    @pytest.mark.parametrize(
        ("frontmatter", "expected_field"),
        [
            ("name: 123\ndescription: A test skill", "'name' field"),
            ('name: "   "\ndescription: A test skill', "'name' field"),
            ("name: my-skill\ndescription: true", "'description' field"),
            ('name: my-skill\ndescription: "   "', "'description' field"),
        ],
    )
    def test_parse_skill_invalid_required_fields_raise_value_error(
        self, frontmatter: str, expected_field: str
    ) -> None:
        """Non-string or blank required fields raise a descriptive ValueError."""
        skill_md = f"---\n{frontmatter}\n---\n# Body\n"
        with pytest.raises(ValueError, match=expected_field):
            SkillParser.parse_skill(skill_md)

    def test_parse_skill_whitespace_only_content_raises_value_error(self) -> None:
        """Whitespace-only body after frontmatter raises ValueError."""
        skill_md = "---\nname: my-skill\ndescription: A test skill\n---\n   \t  "
        with pytest.raises(ValueError, match="markdown content"):
            SkillParser.parse_skill(skill_md)
