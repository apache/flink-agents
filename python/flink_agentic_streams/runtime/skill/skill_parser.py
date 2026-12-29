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
import re
from dataclasses import dataclass
from typing import Any, Dict

import yaml

from flink_agentic_streams.runtime.skill.agent_skill import AgentSkill


@dataclass
class ParsedMarkdown:
    """Result of parsing markdown with frontmatter.

    Contains both the extracted metadata and the markdown content.

    Attributes:
    ----------
    metadata : Dict[str, Any]
        YAML metadata extracted from frontmatter.
    content : str
        Markdown content (without frontmatter).
    """

    metadata: Dict[str, Any]
    content: str


class MarkdownSkillParser:
    """Utility for parsing Markdown files with YAML frontmatter."""

    # Pattern to match YAML frontmatter delimited by standalone --- lines.
    # Group 1 (optional): frontmatter lines (lazy so empty frontmatter stops at
    # the immediate closing ---)
    # Group 2: remaining markdown content (blank lines right after the closing
    # --- are skipped without stripping indentation from the first content line)
    FRONTMATTER_PATTERN = re.compile(
        r"^---[ \t]*(?:\r\n|\n|\r)"
        r"(?:(.*?)(?:\r\n|\n|\r))??"
        r"---[ \t]*(?:(?:\r\n|\n|\r)(?:[ \t]*(?:\r\n|\n|\r))*|$)"
        r"(.*)",
        re.DOTALL,
    )

    @classmethod
    def parse(cls, markdown: str) -> ParsedMarkdown:
        """Parse markdown content with YAML frontmatter.

        Extracts both the YAML metadata and the markdown content.

        Args:
            markdown: Markdown content.

        Returns:
            ParsedMarkdown containing metadata and content.

        Raises:
            ValueError: If YAML syntax is invalid or frontmatter is not a mapping.
        """
        if not markdown:
            return ParsedMarkdown(metadata={}, content="")

        matcher = cls.FRONTMATTER_PATTERN.match(markdown)

        if not matcher:
            # No frontmatter found, treat entire content as markdown
            return ParsedMarkdown(metadata={}, content=markdown)

        yaml_content = (matcher.group(1) or "").strip()
        markdown_content = matcher.group(2)

        if not yaml_content:
            return ParsedMarkdown(metadata={}, content=markdown_content)

        try:
            metadata = yaml.safe_load(yaml_content)
        except Exception as e:
            msg = f"Invalid YAML frontmatter syntax: {e}"
            raise ValueError(msg) from e

        if metadata is None:
            return ParsedMarkdown(metadata={}, content=markdown_content)
        if not isinstance(metadata, dict):
            msg = (
                "Invalid YAML frontmatter syntax: expected a YAML mapping, "
                f"got {type(metadata).__name__}."
            )
            raise ValueError(msg)  # noqa: TRY004 - invalid frontmatter content, not argument type

        return ParsedMarkdown(metadata=metadata, content=markdown_content)


class SkillParser:
    """Parser for creating AgentSkill from SKILL.md content.

    This class provides high-level parsing functionality to create
    AgentSkill instances from raw SKILL.md file content and resources.
    """

    @classmethod
    def parse_skill(
        cls,
        skill_md_content: str,
    ) -> "AgentSkill":
        """Parse SKILL.md content and create an AgentSkill.

        Args:
            skill_md_content: The raw content of SKILL.md file.

        Returns:
            The parsed AgentSkill.

        Raises:
            ValueError: If required fields (name, description) are missing.
        """
        parsed = MarkdownSkillParser.parse(skill_md_content)
        metadata = parsed.metadata

        # Required fields
        name = metadata.get("name")
        description = metadata.get("description")

        if not isinstance(name, str) or not name.strip():
            msg = "The SKILL.md must have a YAML frontmatter including 'name' field."
            raise ValueError(msg)
        if not isinstance(description, str) or not description.strip():
            msg = "The SKILL.md must have a YAML frontmatter including 'description' field."
            raise ValueError(msg)

        if not parsed.content.strip():
            msg = "The SKILL.md must have a markdown content after YAML frontmatter."
            raise ValueError(msg)

        return AgentSkill(
            name=name.strip(),
            description=description.strip(),
            license=metadata.get("license"),
            compatibility=metadata.get("compatibility"),
            metadata=metadata.get("metadata"),
            content=parsed.content,
        )
