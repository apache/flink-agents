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
from typing import Any, List, Mapping

from pydantic import ConfigDict, Field
from typing_extensions import override

from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.tools import ToolExecutionMetadataProvider, ToolResponse
from flink_agentic_streams.api.tools._argument_binding import (
    _BoundToolArguments,
    _extract_dict_arguments,
)
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata, ToolType


def read_java_tool_metadata(data: Mapping[str, Any]) -> ToolMetadata:
    """Read a Java tool schema from a plan or resource context."""
    return ToolMetadata(
        name=data["name"],
        description=data["description"],
        args_schema=json.loads(data["inputSchema"]),
    )


class JavaTool(Tool):
    """Model-facing metadata for a Java tool."""

    model_config = ConfigDict(populate_by_name=True)

    metadata_: ToolMetadata = Field(exclude=True, alias="metadata")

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
        err_msg = f"Java tool '{self.name}' does not support a synchronous Python call."
        raise NotImplementedError(err_msg)


class CallableJavaTool(JavaTool):
    """Forward synchronous calls to the original Java tool without taking ownership."""

    j_tool: Any = Field(exclude=True)
    adapter: Any = Field(exclude=True)

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        if args:
            msg = "Java tools require named arguments"
            raise TypeError(msg)
        return self._invoke(kwargs)

    def _invoke(self, arguments: Mapping[str, Any]) -> Any:
        from flink_agentic_streams.plan.function import _decode_java_tool_result

        return _decode_java_tool_result(
            self.adapter.invokeToolInstance(self.j_tool, arguments)
        )


class CallableJavaMCPTool(CallableJavaTool, ToolExecutionMetadataProvider):
    """Preserve MCP arguments and trace metadata when calling through Java."""

    execution_metadata: dict[str, Any] = Field(exclude=True)

    @classmethod
    @override
    def tool_type(cls) -> ToolType:
        return ToolType.MCP

    @override
    def _bind_arguments(
        self, args: tuple, kwargs: Mapping[str, Any]
    ) -> _BoundToolArguments:
        return _BoundToolArguments.from_dict(args, kwargs)

    @override
    def call(self, *args: Any, **kwargs: Any) -> ToolResponse:
        arguments = _extract_dict_arguments(args, kwargs)
        return self._invoke(arguments)

    @override
    def get_tool_execution_metadata(
        self, parameters: Mapping[str, Any]
    ) -> Mapping[str, Any]:
        return dict(self.execution_metadata)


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
