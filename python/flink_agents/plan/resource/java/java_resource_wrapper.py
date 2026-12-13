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
import json
from typing import TYPE_CHECKING, Any, List, Mapping

from pydantic import ConfigDict, Field
from typing_extensions import override

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.prompts.prompt import Prompt
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agents.plan.resource.java.java_resource_adapter import JavaResourceAdapter

if TYPE_CHECKING:
    from flink_agents.api.skills import SkillSourceSpec


def read_java_tool_metadata(data: Mapping[str, Any]) -> ToolMetadata:
    """Read a Java tool schema from a plan or resource context."""
    return ToolMetadata(
        name=data["name"],
        description=data["description"],
        args_schema=json.loads(data["inputSchema"]),
    )


class JavaTool(Tool):
    """Java Tool reached through the resource bridge.

    Carries the metadata the Java instance exposes. When the runtime injected a
    bridge adapter, ``call`` executes the tool in Java and returns the decoded
    ``ToolResponse``; without one the wrapper stays metadata-only, because a
    Python side that cannot reach the Java instance must not fabricate a result.
    """

    model_config = ConfigDict(populate_by_name=True)

    metadata_: ToolMetadata = Field(exclude=True, alias="metadata")
    j_resource_adapter: Any = Field(default=None, exclude=True)

    @property
    @override
    def metadata(self) -> ToolMetadata:
        """Return the tool metadata."""
        return self.metadata_

    @classmethod
    @override
    def tool_type(cls) -> ToolType:
        """Get the tool type."""
        return ToolType.REMOTE_FUNCTION

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        """Invoke the Java tool through the bridge.

        The LLM tool contract is keyword-only, so positional arguments signal a
        caller that bypassed the tool-call action and is rejected here.
        """
        if args:
            err_msg = "Java tools accept keyword arguments only."
            raise TypeError(err_msg)
        if self.j_resource_adapter is None:
            err_msg = "Java tool is defined in Java and needs to be executed through the Java runtime."
            raise NotImplementedError(err_msg)
        from flink_agents.plan.function import decode_java_tool_result

        return decode_java_tool_result(
            self.j_resource_adapter.invokeResourceTool(
                self.metadata.name, ResourceType.TOOL.value, dict(kwargs)
            )
        )


class CallableJavaTool(JavaTool):
    """Forward synchronous calls to the original Java tool without taking ownership."""

    j_tool: Any = Field(exclude=True)
    adapter: Any = Field(exclude=True)

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        from flink_agents.plan.function import _decode_java_tool_result

        if args:
            msg = "Java tools require named arguments"
            raise TypeError(msg)
        return _decode_java_tool_result(
            self.adapter.invokeToolInstance(self.j_tool, kwargs)
        )


class JavaPrompt(Prompt):
    """Python wrapper for Java's Prompt.

    Both formatting methods act on the same Java instance. ``format_messages``
    crosses to the Java bridge instead of calling the Java instance directly,
    because building that call needs a ``MessageRole`` handle and
    ``pemja.findClass`` resolves class names through the JVM system class
    loader, which cannot see the classes on a job's user-code class loader. The
    role therefore crosses as its wire value, and Java resolves it and maps the
    messages.
    """

    j_prompt: Any = Field(exclude=True)
    j_resource_adapter: Any = Field(exclude=True)
    # The AgentPlan resource name, filled in when discovery registers the
    # wrapper. Formatting never reads it: the wrapper formats the instance it
    # was built around, and a name-less conversion (Java hands Python a prompt
    # it already holds) is still usable.
    name: str = Field(default="", exclude=True)

    @override
    def format_string(self, **kwargs: str) -> str:
        return self.j_prompt.formatString(kwargs)

    @override
    def format_messages(
        self,
        role: MessageRole = MessageRole.SYSTEM,
        variables: Mapping[str, str] | None = None,
    ) -> List[ChatMessage]:
        return [
            ChatMessage.model_validate(message)
            for message in self.j_resource_adapter.formatPromptMessages(
                self.j_prompt, role.value, dict(variables or {})
            )
        ]

    @override
    def close(self) -> None:
        self.j_prompt.close()


class JavaMCPServer(Resource):
    """Python view of a Java MCP server, so the Python runtime can discover it.

    Java owns the server and everything it advertises. This wrapper only asks the
    bridge what the server lists, and returns the same ``JavaTool`` and
    ``JavaPrompt`` wrappers a Python MCP server would yield, so the Python
    discovery flow registers them in its own cache. That is what lets
    ``has_resource`` and ``get_resource`` answer for Java-owned MCP resources
    through the ordinary lookup, instead of a Java-only fallback on every miss.

    ``close`` stays empty for the same ownership reason: Java still holds the
    server, and closing the Python scope must not close it underneath Java.
    """

    name: str
    j_resource_adapter: Any = Field(exclude=True)

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        return ResourceType.MCP_SERVER

    def list_tools(self) -> List[JavaTool]:
        """Return the tools the Java server advertises, as Java wrappers."""
        return [
            JavaTool(
                metadata=ToolMetadata(
                    name=entry["name"],
                    description=entry["description"],
                    args_schema=json.loads(entry["input_schema"]),
                ),
                j_resource_adapter=self.j_resource_adapter,
            )
            for entry in self._advertised("listMCPServerTools")
        ]

    def list_prompts(self) -> List[JavaPrompt]:
        """Return the prompts the Java server advertises, as Java wrappers."""
        return [
            JavaMCPPrompt(
                j_prompt=self.j_resource_adapter.getResource(
                    entry["name"], ResourceType.PROMPT.value
                ),
                j_resource_adapter=self.j_resource_adapter,
                name=entry["name"],
            )
            for entry in self._advertised("listMCPServerPrompts")
        ]

    def _advertised(self, method: str) -> Any:
        """Ask the bridge what the server advertises, naming a missing bridge."""
        try:
            list_resources = getattr(self.j_resource_adapter, method)
        except AttributeError as error:
            msg = (
                f"Java MCP server '{self.name}' needs the Java runtime: its tools"
                " and prompts are discovered through the resource bridge, which a"
                " standalone Python runtime does not have."
            )
            raise RuntimeError(msg) from error
        return list_resources(self.name)


class JavaMCPPrompt(JavaPrompt):
    """Prompt advertised by a Java MCP server.

    The Java resource cache owns the server and everything it advertises, so
    closing this Python wrapper must not close the Java instance underneath it.
    That is the only difference from ``JavaPrompt``, which closes what it wraps:
    discovery registers these wrappers in the Python cache, and the cache closes
    every resource when the scope shuts down.
    """

    @override
    def close(self) -> None:
        """Leave the Java instance to the Java cache."""


class JavaResourceContextWrapper(ResourceContext):
    """Python wrapper for Java ResourceAdapter."""

    def __init__(self, j_resource_adapter: JavaResourceAdapter) -> None:
        """Initialize with a Java ResourceAdapter."""
        self._j_resource_adapter = j_resource_adapter

    @override
    def get_resource(self, name: str, type: ResourceType) -> Resource:
        """Get a resource by name and type."""
        return self._j_resource_adapter.getResource(name, type.value)

    @override
    def get_subagent_tool(self, name: str) -> Tool:
        """Expose Java-owned metadata; Java ToolCallAction executes the call."""
        metadata = json.loads(self._j_resource_adapter.getSubagentToolMetadata(name))
        return JavaTool(metadata=read_java_tool_metadata(metadata))

    @override
    def generate_available_skills_prompt(self, *skill_names: str) -> str:
        """Generate the skill discovery prompt for the given skill names.

        Forwards to the Java ``JavaResourceAdapter#generateAvailableSkillsPrompt``
        so that a Python chat model running inside a Java agent can use skills
        declared on the Java side.
        """
        result = self._j_resource_adapter.generateAvailableSkillsPrompt(
            list(skill_names)
        )
        return result if result is not None else ""

    @override
    def get_skill_dirs(self, *skill_names: str) -> List[str]:
        """Return absolute directory paths for the given skill names."""
        result = self._j_resource_adapter.getSkillDirs(list(skill_names))
        return list(result) if result is not None else []

    @override
    def resolve_skill_names_for_sources(
        self, sources: list["SkillSourceSpec"]
    ) -> List[str]:
        """Resolve skill names from the given source specifications.

        Forwards to the Java ``JavaResourceAdapter#resolveSkillNamesForSources``
        so that a Python chat model running inside a Java agent can expand the
        ``skills_sources`` marker written by a Java-side ``Skills`` object. An
        empty input short-circuits, keeping the no-skill path free of a bridge
        call. The specs cross as plain ``{scheme, params}`` maps, per the bridge
        rule that values entering Java stay flattened.
        """
        if not sources:
            return []
        result = self._j_resource_adapter.resolveSkillNamesForSources(
            [source.model_dump() for source in sources]
        )
        return list(result) if result is not None else []
