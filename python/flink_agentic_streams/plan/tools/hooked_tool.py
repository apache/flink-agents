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

from flink_agentic_streams.api.hooks import (
    CallRejectedError,
    HookExecutionError,
    ToolCallRequest,
    ToolHookContext,
)
from flink_agentic_streams.api.metric_group import MetricGroup
from flink_agentic_streams.api.tools.tool import Tool, ToolType
from flink_agentic_streams.plan.actions.tool_result_utils import (
    to_tool_response,
    tool_execution_failure,
)
from flink_agentic_streams.plan.exceptions import (
    raise_if_framework_fault_or_cancellation,
)
from flink_agentic_streams.plan.hooks import _ToolHookContext, _validate_hook_output
from flink_agentic_streams.plan.tools.function_tool import FunctionTool

_JSON_ARGUMENTS = TypeAdapter(
    dict[str, JsonValue],
    config=ConfigDict(strict=True, allow_inf_nan=False, hide_input_in_errors=True),
)


class HookedTool(Tool):
    """Non-owning view of a tool within one agent scope."""

    _delegate: Tool
    _pre: tuple
    _post: tuple

    def __init__(
        self,
        delegate: Tool,
        pre: tuple,
        post: tuple,
    ) -> None:
        """Create a view without taking ownership of the delegate."""
        super().__init__(
            metadata=delegate.metadata, resource_context=delegate.resource_context
        )
        self._delegate = delegate
        self._pre = pre
        self._post = post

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
    def _apply(hook: Callable, context: ToolHookContext) -> None:
        try:
            _validate_hook_output(context, hook(context))
        except HookExecutionError:
            raise
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            msg = f"Hook failed for tool {context.request.tool_name}"
            raise HookExecutionError(msg) from error

    def _before(self, args: tuple, kwargs: dict) -> ToolHookContext:
        name = self.name if self.metadata is not None else None
        request = ToolCallRequest(name, args, kwargs)
        context = _ToolHookContext(
            self._copy_request(request) if self._pre else request
        )
        for hook in self._pre:
            self._apply(hook, context)
            if context._rejection is not None:
                raise CallRejectedError(context._rejection)
            if context.result is not None:
                break
        return context

    def _validate_and_snapshot(
        self, request: ToolCallRequest
    ) -> ToolCallRequest | None:
        """Validate effective arguments and keep a snapshot only for post-hooks."""
        if not self._pre and not self._post:
            return None
        snapshot = self._copy_request(request)
        return snapshot if self._post else None

    @staticmethod
    def _copy_request(request: ToolCallRequest) -> ToolCallRequest:
        try:
            values = _JSON_ARGUMENTS.validate_python(
                {"args": list(request.args), "kwargs": dict(request.kwargs)}
            )
        except ValidationError as error:
            msg = (
                f"Tool {request.tool_name!r} requires JSON arguments for hooks: {error}"
            )
            raise ValueError(msg) from error
        return ToolCallRequest(
            request.tool_name, tuple(values["args"]), values["kwargs"]
        )

    def _after(self, snapshot: ToolCallRequest | None, result: Any) -> Any:
        if snapshot is None:
            return result
        result = to_tool_response(result)
        for hook in self._post:
            context = _ToolHookContext(deepcopy(snapshot)).set_result(result)
            self._apply(hook, context)
            result = context.result
        return result

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        context = self._before(args, kwargs)
        snapshot = self._validate_and_snapshot(context.request)
        result = context.result
        if result is None:
            try:
                result = self._delegate.call(
                    *context.request.args, **context.request.kwargs
                )
            except Exception as error:
                if not self._post or not isinstance(self._delegate, FunctionTool):
                    raise
                raise_if_framework_fault_or_cancellation(error)
                result = tool_execution_failure(context.request.tool_name, error)
        return self._after(snapshot, result)
