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
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any, Callable, TypeVar

from pydantic import BaseModel, field_validator

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.function import (
    JavaFunction,
    PythonFunction,
)
from flink_agents.api.resource import ResourceType, SerializableResource
from flink_agents.api.stability import experimental, internal
from flink_agents.api.tools.tool import Tool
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
    """Framework-provided context for a single tool call."""

    request: ToolCallRequest
    result: ToolResponse | None

    @abstractmethod
    def with_arguments(
        self,
        *,
        args: tuple[Any, ...] = (),
        kwargs: Mapping[str, Any] | None = None,
    ) -> "ToolHookContext":
        """Replace all arguments before execution, preserving the target tool.

        Omitted positional or keyword arguments become empty.
        """

    @abstractmethod
    def with_result(self, result: ToolResponse) -> "ToolHookContext":
        """Supply or replace a response; None represents no result and is rejected."""

    @abstractmethod
    def reject(self, reason: str) -> "ToolHookContext":
        """Stop this call before the tool executes."""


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


@experimental(since=V1_0_0)
class ChatHookPoint:
    """Hook points surrounding one setup.chat invocation."""

    PRE_CHAT = "pre_chat"
    POST_CHAT = "post_chat"


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class ChatCallArguments:
    """Arguments before the setup prepares the provider request.

    tools=None selects the setup's bound prompt and tools. An empty sequence
    sends the supplied messages without tools. Keep explicit chat arguments
    out of model_params.
    """

    messages: Sequence[ChatMessage]
    prompt_args: Mapping[str, Any] | None = None
    model_params: Mapping[str, Any] = field(default_factory=dict)
    tools: Sequence[Tool] | None = None
    output_schema: OutputSchema | None = None

    def __post_init__(self) -> None:
        """Reject incompatible or incorrectly typed request arguments."""
        if not isinstance(self.messages, Sequence) or any(
            not isinstance(message, ChatMessage) for message in self.messages
        ):
            msg = "Chat hook messages must contain ChatMessage values"
            raise TypeError(msg)
        if self.prompt_args is not None and not isinstance(self.prompt_args, Mapping):
            msg = "Chat hook prompt_args must be a mapping"
            raise TypeError(msg)
        self._validate_model_params()
        if self.tools is not None and (
            not isinstance(self.tools, Sequence)
            or any(not isinstance(tool, Tool) for tool in self.tools)
        ):
            msg = "Chat hook tools must contain Tool resources"
            raise TypeError(msg)
        if self.output_schema is not None and not isinstance(
            self.output_schema, OutputSchema
        ):
            msg = "Chat hook output_schema must be an OutputSchema"
            raise TypeError(msg)
        if self.tools is not None and self.prompt_args is not None:
            msg = "prompt_args cannot be combined with tools"
            raise ValueError(msg)

    def _validate_model_params(self) -> None:
        if not isinstance(self.model_params, Mapping):
            msg = "Chat hook model_params must be a mapping"
            raise TypeError(msg)
        for name in ("messages", "prompt_args", "tools", "output_schema"):
            if name in self.model_params:
                msg = f"Pass {name} as a chat argument, not in model_params"
                raise ValueError(msg)


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class ChatCallRequest:
    """The configured model or deployment identifier, if any, and call arguments."""

    model_name: str | None
    arguments: ChatCallArguments

    def __post_init__(self) -> None:
        """Validate the setup identifier and call arguments."""
        if self.model_name is not None and (
            not isinstance(self.model_name, str) or not self.model_name.strip()
        ):
            msg = "Chat hook model_name must not be blank"
            raise ValueError(msg)
        if not isinstance(self.arguments, ChatCallArguments):
            msg = "Chat hooks require ChatCallArguments"
            raise TypeError(msg)


@experimental(since=V1_0_0)
class ChatHookContext(HookContext, ABC):
    """Framework-provided context for one model call.

    Post-hooks may only replace the result.
    """

    request: ChatCallRequest
    result: ChatResult | None

    @abstractmethod
    def with_arguments(self, arguments: ChatCallArguments) -> "ChatHookContext":
        """Replace all arguments before calling the same setup."""

    @abstractmethod
    def with_result(self, result: ChatResult) -> "ChatHookContext":
        """Supply a result or replace the current result."""

    @abstractmethod
    def reject(self, reason: str) -> "ChatHookContext":
        """Reject before execution, skipping all remaining hooks."""
