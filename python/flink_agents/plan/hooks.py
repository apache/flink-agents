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
"""Internal hook declaration inspection and call state."""

from collections.abc import Mapping
from dataclasses import dataclass, field, replace
from typing import Any

from flink_agents.api.chat_result import ChatResult
from flink_agents.api.hooks import (
    ChatCallArguments,
    ChatCallRequest,
    ChatHookContext,
    ToolCallRequest,
    ToolHookContext,
)
from flink_agents.api.tools.tool_response import ToolResponse


def _is_declared_hook(member: object) -> bool:
    return hasattr(member, "_is_hook") or (
        isinstance(member, staticmethod | classmethod)
        and hasattr(member.__func__, "_is_hook")
    )


@dataclass(frozen=True)
class _ToolHookContext(ToolHookContext):
    """The effective request and result of one tool call."""

    request: ToolCallRequest
    result: ToolResponse | None = None
    _rejection: str | None = field(default=None, repr=False)

    def with_arguments(
        self,
        *,
        args: tuple[Any, ...] = (),
        kwargs: Mapping[str, Any] | None = None,
    ) -> "ToolHookContext":
        """Replace all arguments before execution, preserving the target tool."""
        if self.result is not None:
            msg = "Can only replace arguments before calling the tool"
            raise ValueError(msg)
        request = ToolCallRequest(
            self.request.tool_name, args, {} if kwargs is None else kwargs
        )
        return replace(self, request=request, _rejection=None)

    def with_result(self, result: ToolResponse) -> "ToolHookContext":
        """Supply a result or replace the current result."""
        if not isinstance(result, ToolResponse):
            msg = f"Hook result must be a ToolResponse, got {type(result).__name__}"
            raise TypeError(msg)
        return replace(self, result=result, _rejection=None)

    def reject(self, reason: str) -> "ToolHookContext":
        """Stop this call before the tool executes."""
        if self.result is not None:
            msg = "Cannot reject a completed tool call"
            raise ValueError(msg)
        if not isinstance(reason, str):
            msg = "Tool call rejection reason must be a string"
            raise TypeError(msg)
        return replace(self, _rejection=reason)


@dataclass(frozen=True)
class _ChatHookContext(ChatHookContext):
    """Context for one model call. Post-hooks may only replace the result."""

    request: ChatCallRequest
    result: ChatResult | None = None
    _rejection: str | None = field(default=None, repr=False)

    def with_arguments(self, arguments: ChatCallArguments) -> "ChatHookContext":
        """Replace all arguments before calling the same setup."""
        if self.result is not None:
            msg = "Can only replace arguments before calling the model"
            raise ValueError(msg)
        request = ChatCallRequest(self.request.model_name, arguments)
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
