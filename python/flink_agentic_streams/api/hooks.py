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
"""Hook resources, contexts, and binding declarations."""

import re
from abc import ABC, abstractmethod
from collections.abc import Mapping, MutableMapping, Sequence
from dataclasses import dataclass
from functools import cached_property
from typing import Annotated, Any, Callable, TypeVar

from pydantic import BaseModel, Field, field_validator

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.function import (
    JavaFunction,
    PythonFunction,
)
from flink_agentic_streams.api.resource import ResourceType, SerializableResource
from flink_agentic_streams.api.stability import experimental, internal
from flink_agentic_streams.api.tools.tool_response import ToolResponse


@experimental(since=V1_0_0)
class HookContext:
    """Common type for hook inputs and outputs."""


@experimental(since=V1_0_0)
class ToolHookPoint:
    """Built-in hook points for individual tool calls."""

    PRE_CALL = "pre_call"
    POST_CALL = "post_call"


@experimental(since=V1_0_0)
class CallRejectedError(RuntimeError):
    """A pre-hook rejected a call."""


@experimental(since=V1_0_0)
class HookExecutionError(RuntimeError):
    """A hook failed to transform the context."""


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class ToolCallRequest:
    """Arguments and the tool's own name, or None for an unnamed tool."""

    tool_name: str | None
    args: tuple[Any, ...]
    kwargs: MutableMapping[str, Any]


@experimental(since=V1_0_0)
class ToolHookContext(HookContext, ABC):
    """Mutable context for one tool call. Return the supplied context from the hook.

    Each update method returns this context for chaining.
    """

    @property
    @abstractmethod
    def request(self) -> ToolCallRequest:
        """The current request, including the fixed tool name."""

    @property
    @abstractmethod
    def result(self) -> ToolResponse | None:
        """The current result, or None before a result is supplied."""

    @abstractmethod
    def replace_arguments(
        self,
        *,
        args: tuple[Any, ...] = (),
        kwargs: Mapping[str, Any] | None = None,
    ) -> "ToolHookContext":
        """Replace all arguments before execution, preserving the target tool.

        Keyword arguments are shallow-copied into a mutable dictionary.
        Omitted positional or keyword arguments become empty.
        """

    @abstractmethod
    def set_result(self, result: ToolResponse) -> "ToolHookContext":
        """Supply or replace a response. The result must be a ToolResponse."""

    @abstractmethod
    def reject_tool_call(self, reason: str) -> "ToolHookContext":
        """Reject the call before a result is set. No further updates are allowed."""


_Context = TypeVar("_Context", bound=HookContext)


@experimental(since=V1_0_0)
class Hook(SerializableResource):
    """A named function that transforms a hook context."""

    func: PythonFunction | JavaFunction

    @classmethod
    def resource_type(cls) -> ResourceType:
        """Return the hook resource type."""
        return ResourceType.HOOK

    @classmethod
    def from_callable(cls, func: Callable[[_Context], _Context]) -> "Hook":
        """Register a synchronous module function or static method as a hook.

        The single positional parameter and return value must be annotated
        with the same concrete HookContext type.
        """
        reference = PythonFunction.from_callable(func)
        resolved = reference.as_callable()
        if getattr(resolved, "__func__", resolved) is not getattr(
            func, "__func__", func
        ):
            msg = f"Hook {func.__qualname__} must be importable by its qualified name"
            raise ValueError(msg)
        return cls(func=reference)


_Name = Annotated[str, Field(pattern=r"\S")]


@experimental(since=V1_0_0)
class HookTarget(BaseModel, frozen=True, extra="forbid"):
    """Immutable selection of resources to which a hook binding applies."""

    resource_type: ResourceType
    names: tuple[_Name, ...] | None = Field(
        default=None, min_length=1, exclude_if=lambda v: v is None
    )
    pattern: _Name | None = Field(default=None, exclude_if=lambda v: v is None)
    mcp_server: _Name | None = Field(default=None, exclude_if=lambda v: v is None)

    @classmethod
    def all_tools(cls) -> "HookTarget":
        """Select all visible tools, including MCP and sub-agent tools."""
        return cls(resource_type=ResourceType.TOOL)

    @classmethod
    def tools(cls, names: list[str]) -> "HookTarget":
        """Select a nonempty list of exact tool resource names."""
        if names is None:
            msg = "Expected a list of tool names"
            raise ValueError(msg)
        return cls(resource_type=ResourceType.TOOL, names=names)

    @classmethod
    def tools_matching(cls, pattern: str) -> "HookTarget":
        """Select tools whose full resource name matches the regular expression."""
        if pattern is None:
            msg = "Expected a tool name pattern"
            raise ValueError(msg)
        return cls._matching_tools(pattern, None)

    @classmethod
    def mcp_tools(cls, server_name: str, pattern: str | None = None) -> "HookTarget":
        """Select tools discovered from a named MCP server, optionally by regex."""
        if server_name is None:
            msg = "Expected an MCP server name"
            raise ValueError(msg)
        if pattern is None:
            return cls(resource_type=ResourceType.TOOL, mcp_server=server_name)
        return cls._matching_tools(pattern, server_name)

    @classmethod
    def _matching_tools(cls, pattern: str, server_name: str | None) -> "HookTarget":
        target = cls(
            resource_type=ResourceType.TOOL, mcp_server=server_name, pattern=pattern
        )
        # Validate local declarations. Plans may carry another language's regex.
        _ = target._compiled_pattern
        return target

    @internal
    def model_post_init(self, context: Any) -> None:
        """Validate the structure of the selection."""
        if self.resource_type != ResourceType.TOOL:
            msg = "Expected hook target resource_type 'tool'"
            raise ValueError(msg)
        if self.names is not None and (
            self.pattern is not None or self.mcp_server is not None
        ):
            msg = "Tool names cannot be combined with pattern or mcp_server"
            raise ValueError(msg)

    @cached_property
    def _compiled_pattern(self) -> re.Pattern[str] | None:
        if self.pattern is None:
            return None
        try:
            return re.compile(self.pattern)
        except re.error as e:
            msg = f"Invalid tool name pattern '{self.pattern}': {e}"
            raise ValueError(msg) from e

    def _matches(self, name: str, mcp_server_name: str | None) -> bool:
        return (
            (self.mcp_server is None or self.mcp_server == mcp_server_name)
            and (self.names is None or name in self.names)
            and (
                self._compiled_pattern is None
                or self._compiled_pattern.fullmatch(name) is not None
            )
        )


def _hook_names(values: Sequence[str]) -> tuple[str, ...]:
    if isinstance(values, str | bytes | bytearray) or not isinstance(values, Sequence):
        msg = "Hooks must be an ordered sequence of names"
        raise ValueError(msg)  # noqa: TRY004 - Pydantic validation failure
    if any(not isinstance(name, str) or not name.strip() for name in values):
        msg = "Hook names must be non-blank strings"
        raise ValueError(msg)
    return tuple(values)


@internal
class HookBinding(BaseModel, frozen=True, extra="forbid"):
    """One local binding declaration, in registration order."""

    target: HookTarget
    hook_point: str
    hooks: tuple[str, ...]

    @field_validator("hook_point")
    @classmethod
    def _require_name(cls, value: str) -> str:
        if not value.strip():
            msg = "Hook point must not be blank"
            raise ValueError(msg)
        return value

    _validate_hooks = field_validator("hooks", mode="before")(_hook_names)
