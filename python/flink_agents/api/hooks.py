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

from abc import ABC, abstractmethod
from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any, Callable, TypeVar

from pydantic import BaseModel, field_validator

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.function import (
    JavaFunction,
    PythonFunction,
)
from flink_agents.api.resource import ResourceType, SerializableResource
from flink_agents.api.stability import experimental, internal
from flink_agents.api.tools.tool_response import ToolResponse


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
    kwargs: Mapping[str, Any]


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


@internal
class HookBinding(BaseModel, frozen=True):
    """One local binding declaration, in registration order."""

    resource_type: ResourceType
    target_name: str
    hook_point: str
    hooks: tuple[str, ...]

    @field_validator("target_name", "hook_point")
    @classmethod
    def _require_name(cls, value: str) -> str:
        if not value.strip():
            msg = "Hook target and point must not be blank"
            raise ValueError(msg)
        return value

    @field_validator("hooks")
    @classmethod
    def _require_hook_names(cls, values: tuple[str, ...]) -> tuple[str, ...]:
        if any(not name.strip() for name in values):
            msg = "Hook names must not be blank"
            raise ValueError(msg)
        return values
