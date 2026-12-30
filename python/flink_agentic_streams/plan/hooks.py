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
"""Internal hook contexts and result validation."""

import logging
from collections.abc import Mapping
from copy import deepcopy
from dataclasses import replace
from typing import Any

from pydantic import ConfigDict, JsonValue, TypeAdapter

from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.hooks import (
    ChatCallArguments,
    ChatCallRequest,
    ChatHookContext,
    HookContext,
    HookExecutionError,
    ToolCallRequest,
    ToolHookContext,
)
from flink_agentic_streams.api.tools.tool_response import ToolResponse

_logger = logging.getLogger(__name__)

_JSON_ARGUMENTS = TypeAdapter(
    dict[str, JsonValue],
    config=ConfigDict(strict=True, allow_inf_nan=False, hide_input_in_errors=True),
)


def _copy_json_arguments(arguments: dict[str, Any]) -> dict[str, Any]:
    """Validate and copy the JSON values in a hook request."""
    return _JSON_ARGUMENTS.validate_python(arguments)


def _validate_hook_output(ctx: HookContext, returned: HookContext) -> None:
    if returned is not ctx:
        kind = "tool" if isinstance(ctx, ToolHookContext) else "chat"
        msg = f"A {kind} hook must return the supplied context"
        raise HookExecutionError(msg)


class _ToolHookContext(ToolHookContext):
    """The effective request and result of one tool call."""

    def __init__(self, request: ToolCallRequest) -> None:
        self._request = request
        self._result: ToolResponse | None = None
        self._rejection: str | None = None

    @property
    def request(self) -> ToolCallRequest:
        return self._request

    @property
    def result(self) -> ToolResponse | None:
        return self._result

    def _check_not_rejected(self) -> None:
        if self._rejection is not None:
            msg = "Tool call has already been rejected"
            raise ValueError(msg)

    def replace_arguments(
        self,
        *,
        args: tuple[Any, ...] = (),
        kwargs: Mapping[str, Any] | None = None,
    ) -> "ToolHookContext":
        """Replace all arguments before execution, preserving the target tool."""
        self._check_not_rejected()
        if self.result is not None:
            msg = "Can only replace arguments before calling the tool"
            raise ValueError(msg)
        self._request = ToolCallRequest(
            self.request.tool_name, args, {} if kwargs is None else dict(kwargs)
        )
        return self

    def set_result(self, result: ToolResponse) -> "ToolHookContext":
        """Supply a result or replace the current result."""
        self._check_not_rejected()
        if not isinstance(result, ToolResponse):
            msg = f"Hook result must be a ToolResponse, got {type(result).__name__}"
            raise TypeError(msg)
        self._result = result
        return self

    def reject_tool_call(self, reason: str) -> "ToolHookContext":
        """Stop this call before the tool executes."""
        self._check_not_rejected()
        if self.result is not None:
            msg = "Cannot reject a completed tool call"
            raise ValueError(msg)
        if not isinstance(reason, str):
            msg = "Tool call rejection reason must be a string"
            raise TypeError(msg)
        self._rejection = reason
        return self


class _ChatHookContext(ChatHookContext):
    """Mutable state for one chat hook invocation."""

    def __init__(
        self,
        request: ChatCallRequest,
        result: ChatResult | None = None,
    ) -> None:
        self._request = request
        self._result = result
        self._replacement: ChatMessage | None = None
        self._rejection: str | None = None

    @property
    def request(self) -> ChatCallRequest:
        return self._request

    @property
    def result(self) -> ChatResult | None:
        return deepcopy(self._result)

    def _check_not_rejected(self) -> None:
        if self._rejection is not None:
            msg = "Chat call has already been rejected"
            raise ValueError(msg)

    def replace_arguments(self, arguments: ChatCallArguments) -> "ChatHookContext":
        """Replace all arguments before calling the same setup."""
        self._check_not_rejected()
        if self._result is not None:
            msg = "Can only replace arguments before calling the model"
            raise ValueError(msg)
        if (
            not self.request.tools_allowed
            and isinstance(arguments, ChatCallArguments)
            and arguments.tool_names
        ):
            _logger.warning(
                "Ignoring tool selection for setup '%s' because tools are disabled.",
                self.request.setup_name,
            )
            arguments = replace(arguments, tool_names=())
        self._request = ChatCallRequest(
            self.request.setup_name,
            arguments,
            self.request.output_schema,
            tools_allowed=self.request.tools_allowed,
        )
        return self

    def set_result_message(self, message: ChatMessage) -> "ChatHookContext":
        """Keep the model invocation metadata when replacing the response."""
        self._check_not_rejected()
        if not isinstance(message, ChatMessage):
            msg = "Chat hooks require a ChatMessage"
            raise TypeError(msg)
        previous = self._result
        self._result = (
            ChatResult(message=message)
            if previous is None
            else ChatResult(
                message=message,
                model=previous.model,
                response_id=previous.response_id,
                usage=previous.usage,
                finish_reason=previous.finish_reason,
                metadata=previous.metadata,
            )
        )
        self._replacement = message
        return self

    def reject_chat_call(self, reason: str) -> "ChatHookContext":
        """Reject before execution, skipping all remaining hooks."""
        self._check_not_rejected()
        if self._result is not None:
            msg = "Cannot reject a completed model call"
            raise ValueError(msg)
        if not isinstance(reason, str):
            msg = "Model call rejection reason must be a string"
            raise TypeError(msg)
        self._rejection = reason
        return self
