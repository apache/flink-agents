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
"""Runtime tool binding and async hook execution."""

import inspect
from typing import Any, Callable

from typing_extensions import override

from flink_agents.api.function import JavaFunction
from flink_agents.api.hooks import ToolHookContext
from flink_agents.api.runner_context import AsyncFuture, Outcome, RunnerContext
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.tools.async_tool import AsyncTool, ToolCallContext
from flink_agents.plan.tools.hooked_tool import HookedTool
from flink_agents.runtime.async_future import SchedulableFuture, map_future

_NAMED_PARAMETERS_REQUIRED = "Java tool hooks require named tool parameters"


class AsyncHookedTool(HookedTool, AsyncTool):
    """Keep the delegate's scheduling and durability when applying hooks."""

    @override
    async def call_async(
        self, ctx: RunnerContext, call_context: ToolCallContext, /, **kwargs: Any
    ) -> AsyncFuture:
        context = self._before((), kwargs)
        snapshot = self._snapshot_for_post_hooks(context.request)
        if context.result is not None:
            completed = SchedulableFuture(ctx)
            completed._complete(Outcome.success(self._after(snapshot, context.result)))
            return completed
        if context.request.args:
            msg = "Async tool calls require keyword arguments"
            raise ValueError(msg)
        future = await self.delegate.call_async(
            ctx, call_context, **context.request.kwargs
        )
        if snapshot is None:
            return future
        return map_future(future, lambda result: self._after(snapshot, result))


def java_tool_hook(
    adapter: Any, fn: JavaFunction, tool: Tool
) -> Callable[[ToolHookContext], ToolHookContext]:
    """Use the existing tool response representation at the JVM boundary."""
    from flink_agents.plan.function import PythonFunction
    from flink_agents.plan.tools.function_tool import FunctionTool
    from flink_agents.runtime.python_java_utils import (
        decode_tool_hook_context,
        encode_tool_hook_context,
    )

    func = (
        tool.func.as_callable()
        if isinstance(tool, FunctionTool) and isinstance(tool.func, PythonFunction)
        else tool.call
    )
    try:
        signature = inspect.signature(func)
    except (TypeError, ValueError):
        # Callables without signature metadata can still cross by keyword.
        signature = None
    positional_only = (
        tuple(p for p in signature.parameters.values() if p.kind is p.POSITIONAL_ONLY)
        if signature is not None
        else ()
    )

    def apply(ctx: ToolHookContext) -> ToolHookContext:
        kwargs = dict(ctx.request.kwargs)
        # The Java parameter map reserves these names for positional values.
        for param in positional_only:
            if param.name in kwargs:
                msg = (
                    "Cannot pass tool arguments to a Java hook: "
                    f"keyword argument {param.name!r} conflicts with the "
                    "positional-only parameter of the same name."
                )
                raise ValueError(msg)
        positional_names = ()
        if ctx.request.args:
            if signature is None:
                raise ValueError(_NAMED_PARAMETERS_REQUIRED)
            # Bind only positional values: later pre-hooks can consume extra keywords.
            bound = signature.bind_partial(*ctx.request.args)
            positional_names = tuple(bound.arguments)
            for name, value in bound.arguments.items():
                if signature.parameters[name].kind is inspect.Parameter.VAR_POSITIONAL:
                    raise ValueError(_NAMED_PARAMETERS_REQUIRED)
                if name in kwargs:
                    msg = f"multiple values for argument {name!r}"
                    raise TypeError(msg)
                kwargs[name] = value
        data = adapter.invokeJavaToolHook(
            fn.qualname,
            fn.method_name,
            fn.parameter_types,
            encode_tool_hook_context(ctx, kwargs),
        )
        updated = dict(data["kwargs"])
        # Supply defaults only for gaps before a later positional-only argument.
        args = []
        for param in reversed(positional_only):
            if param.name in updated:
                args.append(updated.pop(param.name))
            elif args:
                if param.default is param.empty:
                    msg = f"Missing required positional-only argument: {param.name}"
                    raise TypeError(msg)
                args.append(param.default)
        args.reverse()
        # Restore the original positional prefix when its arguments are still present.
        for name in positional_names[len(args) :]:
            if (
                name not in updated
                or signature.parameters[name].kind
                is not inspect.Parameter.POSITIONAL_OR_KEYWORD
            ):
                break
            args.append(updated.pop(name))
        return decode_tool_hook_context(data, tuple(args), updated)

    return apply
