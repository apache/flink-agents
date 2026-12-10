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
"""Executable plan representation of a hook function."""

import inspect
from collections.abc import Callable, Mapping
from functools import partial
from typing import Any, get_type_hints

from pydantic import PrivateAttr

from flink_agents.api.hooks import (
    ChatHookContext,
    HookContext,
    ToolCallRequest,
    ToolHookContext,
)
from flink_agents.api.resource import ResourceType, SerializableResource
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.function import (
    JavaFunction,
    PythonFunction,
    _decode_java_tool_result,
    _encode_python_tool_result,
)
from flink_agents.plan.hooks import _ToolHookContext, _validate_hook_output


class Hook(SerializableResource):
    """Resolve and execute a hook independently of its hook chain."""

    function: PythonFunction | JavaFunction
    _context_type: type[HookContext] | None = PrivateAttr(default=None)
    _adapter: Any = PrivateAttr(default=None)

    @classmethod
    def resource_type(cls) -> ResourceType:
        """Return the resource type used for hook lookup."""
        return ResourceType.HOOK

    def set_java_resource_adapter(self, adapter: Any) -> None:
        """Inject the runtime bridge for a Java function."""
        self._adapter = adapter

    def model_post_init(self, __context: Any, /) -> None:
        """Validate local hook signatures when the executable resource is built."""
        if isinstance(self.function, PythonFunction):
            self._context_type = _context_type(self.function.as_callable())

    def _validate_context(self, context_type: type[HookContext], kind: str) -> None:
        if self._context_type is not None and not issubclass(
            context_type, self._context_type
        ):
            msg = f"Incompatible context type for {kind} hook {self.function.qualname}"
            raise TypeError(msg)

    def _require_java_resource_adapter(self, kind: str) -> Any:
        if self._adapter is None:
            msg = f"Java {kind} hook needs a Java runtime"
            raise RuntimeError(msg)
        return self._adapter

    def validate_for_tool(self) -> None:
        """Check the hook without resolving or calling its target tool."""
        if isinstance(self.function, PythonFunction):
            self._validate_context(ToolHookContext, "tool")
        else:
            self._require_java_resource_adapter("tool")

    def validate_for_chat(self) -> None:
        """Check the hook without opening the model."""
        if isinstance(self.function, PythonFunction):
            self._validate_context(ChatHookContext, "chat")
        else:
            self._require_java_resource_adapter("chat")

    def for_chat(self) -> Callable[[ChatHookContext], ChatHookContext]:
        """Bind a hook to chat calls."""
        self.validate_for_chat()
        return self.call_chat

    def call_chat(self, ctx: ChatHookContext) -> ChatHookContext:
        """Execute one chat hook on the supplied context."""
        self.validate_for_chat()
        if isinstance(self.function, PythonFunction):
            _validate_hook_output(ctx, self.function(ctx))
            return ctx
        from flink_agents.plan.chat.hook_context_codec import (
            decode_context,
            encode_context,
        )

        fn = self.function
        data = self._adapter.invokeJavaChatHook(
            fn.qualname, fn.method_name, fn.parameter_types, encode_context(ctx)
        )
        updated = decode_context(data)
        if ctx.result is None:
            ctx.replace_arguments(updated.request.arguments)
        if updated._rejection is not None:
            return ctx.reject_chat_call(updated._rejection)
        if updated.result is not None:
            ctx.set_result(updated.result)
        return ctx

    def for_tool(self, tool: Tool) -> Callable:
        """Bind positional argument handling to this particular Python tool."""
        self.validate_for_tool()
        if isinstance(self.function, PythonFunction):
            return self.call
        return partial(self.call, tool=tool)

    def call(
        self, ctx: ToolHookContext, *, tool: Tool | None = None
    ) -> ToolHookContext:
        """Execute one hook on the supplied context."""
        if isinstance(self.function, PythonFunction):
            self._validate_context(ToolHookContext, "tool")
            _validate_hook_output(ctx, self.function(ctx))
            return ctx
        adapter = self._require_java_resource_adapter("tool")
        fn = self.function
        if tool is None:
            msg = "Java tool hooks must be bound to a tool"
            raise RuntimeError(msg)
        bound = tool._bind_arguments(ctx.request.args, ctx.request.kwargs)
        data = adapter.invokeJavaToolHook(
            fn.qualname,
            fn.method_name,
            fn.parameter_types,
            encode_tool_hook_context(ctx, bound.arguments),
        )
        if ctx.result is None:
            args, kwargs = bound.restore(data["kwargs"])
            ctx.replace_arguments(args=args, kwargs=kwargs)
        return _apply_outcome(ctx, data)


def _context_type(func: Callable) -> type[HookContext]:
    """Validate a hook declaration and resolve its accepted context type."""
    if not inspect.isfunction(func) or "<" in func.__qualname__:
        msg = "Hook must be a module function or a static method"
        raise ValueError(msg)
    owner = inspect.getmodule(func)
    *path, name = func.__qualname__.split(".")
    for part in path:
        owner = getattr(owner, part, None)
    if path and not isinstance(inspect.getattr_static(owner, name), staticmethod):
        msg = f"Hook {func.__qualname__} must be a static method"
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


def encode_tool_hook_context(ctx: ToolHookContext, kwargs: Mapping[str, Any]) -> dict:
    """Encode the effective request and any supplied result or rejection."""
    data = {"name": ctx.request.tool_name, "kwargs": dict(kwargs)}
    if ctx.result is not None:
        data["result"] = _encode_python_tool_result(ctx.result)
    if ctx._rejection is not None:
        data["rejection"] = ctx._rejection
    return data


def decode_tool_hook_context(data: dict, kwargs: dict) -> ToolHookContext:
    """Restore a Java tool call with named arguments."""
    return _apply_outcome(
        _ToolHookContext(ToolCallRequest(data["name"], (), kwargs)), data
    )


def _apply_outcome(ctx: ToolHookContext, data: dict) -> ToolHookContext:
    if ctx.result is not None or "result" in data:
        ctx.set_result(_decode_java_tool_result(data.get("result")))
    if "rejection" in data:
        ctx.reject_tool_call(data["rejection"])
    return ctx
