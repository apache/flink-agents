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
"""Internal hook declaration inspection and tool call state."""

from collections.abc import Mapping
from typing import Any

from flink_agents.api.hooks import HookExecutionError, ToolCallRequest, ToolHookContext
from flink_agents.api.tools.tool_response import ToolResponse


def _is_declared_hook(member: object) -> bool:
    return hasattr(member, "_is_hook") or (
        isinstance(member, staticmethod | classmethod)
        and hasattr(member.__func__, "_is_hook")
    )


def _validate_hook_output(ctx: ToolHookContext, returned: ToolHookContext) -> None:
    if returned is not ctx:
        msg = "A tool hook must return the supplied context"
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
