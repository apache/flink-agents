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
"""Public ResourceContext interface.

Defines the capabilities available to a Resource during execution.
The implementation lives in :mod:`flink_agentic_streams.runtime.resource_context`.
"""

from abc import ABC, abstractmethod
from typing import TYPE_CHECKING, List

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.stability import experimental, internal, stable

if TYPE_CHECKING:
    from flink_agentic_streams.api.resource import Resource, ResourceType
    from flink_agentic_streams.api.skills import SkillSourceSpec
    from flink_agentic_streams.api.tools.tool import Tool


@stable(since=V1_0_0)
class ResourceContext(ABC):
    """Base abstract class for Resource Context."""

    @experimental(since=V1_0_0)
    @abstractmethod
    def get_subagent_tool(self, name: str) -> "Tool":
        """Get a tool view of a subagent in this scope.

        Across languages, the view may expose only metadata while the owning
        runtime executes the tool.
        """

    @abstractmethod
    def get_resource(self, name: str, resource_type: "ResourceType") -> "Resource":
        """Get a resource visible in the current scope, including inherited resources.

        Raises an exception if the resource cannot be found or initialized.
        """

    @abstractmethod
    def generate_available_skills_prompt(self, *skill_names: str) -> str:
        """Generate the available skills prompt for the given skill names.

        Returns empty string if no skills are configured.
        """

    @abstractmethod
    def get_skill_dirs(self, *skill_names: str) -> List[str]:
        """Return absolute directory paths for the given skill names.

        Returns an empty list if no skills are configured or none of the
        requested skills are filesystem-backed.
        """

    @internal
    def resolve_skill_names_for_sources(
        self, sources: list["SkillSourceSpec"]
    ) -> List[str]:
        """Resolve skill names from the given source specifications.

        At plan time, a descriptor may record a set of source specs as a marker
        meaning "all skills from these sources." At runtime, this method resolves
        the marker into actual skill names by looking up the sources in the
        agent's ``SkillManager``.

        Returns an empty list if no skills are configured or the sources are not
        loaded.

        Deliberately not abstract, mirroring the Java ``ResourceContext``
        ``default`` method: the empty default keeps ``ResourceContext``
        subclasses that predate skill-source resolution instantiable instead of
        breaking them.
        """
        return []
