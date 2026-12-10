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
"""Tool view with ordered pre- and post-call transformations."""

from copy import deepcopy
from typing import Any, Callable

from pydantic import ConfigDict, JsonValue, TypeAdapter, ValidationError
from typing_extensions import override

from flink_agents.api.hooks import (
    CallRejectedError,
    Hook,
    HookExecutionError,
    ToolCallRequest,
    ToolHookContext,
    _ToolHookContext,
)
from flink_agents.api.metric_group import MetricGroup
from flink_agents.api.tools.tool import Tool, ToolType
from flink_agents.api.tools.tool_response import ToolResponse
from flink_agents.plan.exceptions import raise_if_framework_fault_or_cancellation

_JSON_ARGUMENTS = TypeAdapter(
    dict[str, JsonValue],
    config=ConfigDict(strict=True, allow_inf_nan=False, hide_input_in_errors=True),
)


class HookedTool(Tool):
    """Non-owning view of a tool within one agent scope."""

    _delegate: Tool
    _pre: tuple
    _post: tuple
    _target: str

    def __init__(
        self,
        name: str,
        delegate: Tool,
        pre: tuple,
        post: tuple,
        *,
        requires_tool_response: bool = False,
    ) -> None:
        """Create a view without taking ownership of the delegate."""
        super().__init__(
            metadata=delegate.metadata, resource_context=delegate.resource_context
        )
        self._target = name
        self._delegate = delegate
        self._pre = pre
        self._post = post
        self._requires_tool_response = requires_tool_response

    @override
    def tool_type(self) -> ToolType:
        return self._delegate.tool_type()

    @override
    def set_metric_group(self, metric_group: MetricGroup) -> None:
        self._delegate.set_metric_group(metric_group)

    @property
    @override
    def metric_group(self) -> MetricGroup | None:
        """Read the metric group currently bound to the delegate."""
        return self._delegate.metric_group

    @property
    def delegate(self) -> Tool:
        """Underlying tool used to inspect execution capabilities."""
        return self._delegate

    @staticmethod
    def resolve_hook(function: Callable) -> Callable:
        """Check that a declared hook can receive the tool context."""
        if not issubclass(ToolHookContext, Hook._context_type(function)):
            msg = f"Incompatible context type for tool hook {function.__qualname__}"
            raise TypeError(msg)

        def apply(context: ToolHookContext) -> ToolHookContext:
            updated = function(context)
            HookedTool.validate_output(context, updated)
            return updated

        return apply

    @staticmethod
    def _apply(hook: Callable, context: ToolHookContext) -> ToolHookContext:
        try:
            return hook(context)
        except HookExecutionError:
            raise
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            msg = f"Hook failed for tool {context.request.tool_name}"
            raise HookExecutionError(msg) from error

    @staticmethod
    def validate_output(context: ToolHookContext, updated: ToolHookContext) -> None:
        """Validate the tool identity and the operations allowed at this stage."""
        if (
            not isinstance(updated, ToolHookContext)
            or not isinstance(updated.request, ToolCallRequest)
            or updated.request.tool_name != context.request.tool_name
        ):
            msg = "Hook returned an invalid tool context"
            raise HookExecutionError(msg)
        if context._has_result and (
            not updated._has_result
            or updated.request is not context.request
            or updated._rejection is not None
        ):
            msg = "A post-hook may only replace the result"
            raise HookExecutionError(msg)

    def _before(self, args: tuple, kwargs: dict) -> ToolHookContext:
        context = _ToolHookContext(ToolCallRequest(self._target, args, kwargs))
        for hook in self._pre:
            context = self._apply(hook, context)
            if context._rejection is not None:
                raise CallRejectedError(context._rejection)
            if context._has_result:
                break
        return context

    def _snapshot_for_post_hooks(
        self, request: ToolCallRequest
    ) -> ToolCallRequest | None:
        if not self._post:
            return None
        try:
            values = _JSON_ARGUMENTS.validate_python(
                {"args": list(request.args), "kwargs": dict(request.kwargs)}
            )
        except ValidationError as error:
            msg = (
                f"Tool {self._target!r} requires JSON arguments for post-hooks: {error}"
            )
            raise ValueError(msg) from error
        return ToolCallRequest(
            request.tool_name, tuple(values["args"]), values["kwargs"]
        )

    def _after(self, snapshot: ToolCallRequest | None, result: Any) -> Any:
        if self._requires_tool_response:
            require_tool_response(self._target, result)
        if snapshot is not None:
            for hook in self._post:
                context = _ToolHookContext(deepcopy(snapshot)).with_result(result)
                result = self._apply(hook, context).result
                if self._requires_tool_response:
                    require_tool_response(self._target, result)
        return result

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        context = self._before(args, kwargs)
        snapshot = self._snapshot_for_post_hooks(context.request)
        result = context.result
        if not context._has_result:
            result = self._delegate.call(
                *context.request.args, **context.request.kwargs
            )
        return self._after(snapshot, result)


def require_tool_response(target: str, result: Any) -> None:
    """Check a Python result before passing it through a Java-bound hook chain."""
    if not isinstance(result, ToolResponse):
        msg = (
            f"Tool {target!r} has a Java hook and requires a ToolResponse result, "
            f"got {type(result).__name__}"
        )
        raise TypeError(msg)
