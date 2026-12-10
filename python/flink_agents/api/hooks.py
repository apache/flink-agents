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

import inspect
from dataclasses import dataclass, field, replace
from typing import Any, Callable, Mapping, Sequence, TypeVar, get_type_hints

from pydantic import BaseModel, field_validator

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.function import (
    JavaFunction,
    PythonFunction,
)
from flink_agents.api.resource import ResourceType, SerializableResource
from flink_agents.api.stability import internal
from flink_agents.api.tools.tool import Tool


def _is_declared_hook(member: object) -> bool:
    return hasattr(member, "_is_hook") or (
        isinstance(member, staticmethod | classmethod)
        and hasattr(member.__func__, "_is_hook")
    )


class HookContext:
    """Common type for hook inputs and outputs."""


_Context = TypeVar("_Context", bound=HookContext)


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
        cls._context_type(func)
        return cls(func=PythonFunction.from_callable(func))

    @staticmethod
    def _context_type(func: Callable) -> type[HookContext]:
        """Validate a hook declaration and resolve its accepted context type."""
        if not inspect.isfunction(func) or "<" in func.__qualname__:
            msg = "Hook must be a module function or a static method"
            raise ValueError(msg)
        owner = inspect.getmodule(func)
        *path, name = func.__qualname__.split(".")
        for part in path:
            owner = getattr(owner, part, None)
        declared = inspect.getattr_static(owner, name, None)
        if path:
            if not isinstance(owner, type) or not isinstance(declared, staticmethod):
                msg = f"Hook {func.__qualname__} must be a static method"
                raise ValueError(msg)
            declared = declared.__func__
        if declared is not func:
            msg = f"Hook {func.__qualname__} must be importable by its qualified name"
            raise ValueError(msg)
        if (
            inspect.iscoroutinefunction(func)
            or inspect.isgeneratorfunction(func)
            or inspect.isasyncgenfunction(func)
        ):
            msg = f"Hook {func.__qualname__} must synchronously return its context"
            raise ValueError(msg)
        parameters = list(inspect.signature(func).parameters.values())
        if len(parameters) != 1 or parameters[0].kind not in (
            inspect.Parameter.POSITIONAL_ONLY,
            inspect.Parameter.POSITIONAL_OR_KEYWORD,
        ):
            msg = "Hook must accept one positional context parameter"
            raise ValueError(msg)
        try:
            hints = get_type_hints(func, localns=vars(owner) if path else None)
        except (NameError, TypeError) as exc:
            msg = f"Cannot resolve annotations for hook {func.__qualname__}"
            raise ValueError(msg) from exc
        context = hints.get(parameters[0].name)
        if (
            not isinstance(context, type)
            or not issubclass(context, HookContext)
            or hints.get("return") is not context
        ):
            msg = (
                f"Hook {func.__qualname__} must annotate its parameter and return "
                "with the same HookContext type"
            )
            raise ValueError(msg)
        return context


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


class ChatHookPoint:
    """Hook points surrounding one setup.chat invocation."""

    PRE_CHAT = "pre_chat"
    POST_CHAT = "post_chat"


class CallRejectedError(RuntimeError):
    """A pre-hook rejected a call."""


class HookExecutionError(RuntimeError):
    """A hook failed to transform the context."""


@dataclass(frozen=True)
class ChatCallRequest:
    """Setup call arguments, before the setup prepares the provider request.

    None tools selects the setup's bound prompt and tools; an empty sequence
    sends messages as given without tools. model_name identifies the setup.
    """

    model_name: str
    messages: Sequence[ChatMessage]
    prompt_args: Mapping[str, Any] | None = None
    model_params: Mapping[str, Any] = field(default_factory=dict)
    tools: Sequence[Tool] | None = None
    output_schema: OutputSchema | None = None

    def __post_init__(self) -> None:
        """Reject incompatible or incorrectly typed request arguments."""
        if not isinstance(self.model_name, str) or not self.model_name.strip():
            msg = "Chat hook model_name must not be blank"
            raise ValueError(msg)
        if not isinstance(self.messages, Sequence) or any(
            not isinstance(message, ChatMessage) for message in self.messages
        ):
            msg = "Chat hook messages must contain ChatMessage values"
            raise TypeError(msg)
        if self.prompt_args is not None and not isinstance(self.prompt_args, Mapping):
            msg = "Chat hook prompt_args must be a mapping"
            raise TypeError(msg)
        if not isinstance(self.model_params, Mapping):
            msg = "Chat hook model_params must be a mapping"
            raise TypeError(msg)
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


@dataclass(frozen=True)
class ChatHookContext(HookContext):
    """Context for one model call. Post-hooks may only replace the result."""

    request: ChatCallRequest
    result: ChatResult | None = None
    _rejection: str | None = field(default=None, repr=False)

    def with_request(self, request: ChatCallRequest) -> "ChatHookContext":
        """Change arguments before calling the same setup."""
        if self.result is not None or request.model_name != self.request.model_name:
            msg = "Can only replace the request before calling the same model"
            raise ValueError(msg)
        return replace(self, request=request, _rejection=None)

    def with_result(self, result: ChatResult) -> "ChatHookContext":
        """Supply a result or replace the current result."""
        if not isinstance(result, ChatResult):
            msg = "Chat hooks require a ChatResult"
            raise TypeError(msg)
        return replace(self, result=result, _rejection=None)

    def reject(self, reason: str) -> "ChatHookContext":
        """Reject before execution, skipping all remaining hooks."""
        if self.result is not None:
            msg = "Cannot reject a completed model call"
            raise ValueError(msg)
        if not isinstance(reason, str):
            msg = "Model call rejection reason must be a string"
            raise TypeError(msg)
        return replace(self, _rejection=reason)
