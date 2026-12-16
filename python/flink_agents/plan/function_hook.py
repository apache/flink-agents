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
from typing import Any, TypeVar, get_type_hints

from pydantic import PrivateAttr

from flink_agents.api.chat_result import ChatResult
from flink_agents.api.hooks import (
    ChatCallRequest,
    ChatHookContext,
    HookContext,
    HookExecutionError,
    ToolCallRequest,
    ToolHookContext,
)
from flink_agents.api.resource import ResourceType, SerializableResource
from flink_agents.api.tools.tool import Tool, ToolType
from flink_agents.api.tools.tool_response import ToolResponse
from flink_agents.plan.function import (
    JavaFunction,
    PythonFunction,
    _decode_java_tool_result,
    _encode_python_tool_result,
)
from flink_agents.plan.hooks import _ChatHookContext, _ToolHookContext
from flink_agents.plan.tools.function_tool import FunctionTool

_Context = TypeVar("_Context", ToolHookContext, ChatHookContext)
_NAMED_PARAMETERS_REQUIRED = "Java tool hooks require named tool parameters"


class FunctionHook(SerializableResource):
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

    def _require_java_resource_adapter(self) -> Any:
        if self._adapter is None:
            msg = "Java tool hook needs a Java runtime"
            raise RuntimeError(msg)
        return self._adapter

    @staticmethod
    def _chat_adapter(resources: Any) -> Any:
        # The binding scope can differ from the scope declaring an inherited hook.
        adapter = (
            resources.get_java_resource_adapter() if resources is not None else None
        )
        if adapter is None:
            msg = "Java chat hook needs a Java runtime"
            raise RuntimeError(msg)
        return adapter

    def for_chat(
        self, resources: Any = None
    ) -> Callable[[ChatHookContext], ChatHookContext]:
        """Bind a chat hook to the scope that resolves its tool references."""
        if isinstance(self.function, PythonFunction):
            self._validate_context(ChatHookContext, "chat")
            return self.call
        self._chat_adapter(resources)
        return partial(self.call, resources=resources)

    def for_tool(self, tool: Tool) -> Callable[[ToolHookContext], ToolHookContext]:
        """Bind positional argument handling to this particular Python tool."""
        if isinstance(self.function, PythonFunction):
            self._validate_context(ToolHookContext, "tool")
            return self.call
        self._require_java_resource_adapter()
        if tool.tool_type() == ToolType.MCP:
            return partial(self.call, is_mcp=True)
        func = (
            tool.func.as_callable()
            if isinstance(tool, FunctionTool) and isinstance(tool.func, PythonFunction)
            else tool.call
        )
        try:
            signature = inspect.signature(func)
        except (TypeError, ValueError):
            signature = None
        return partial(self.call, signature=signature)

    def call(
        self,
        ctx: _Context,
        *,
        signature: inspect.Signature | None = None,
        resources: Any = None,
        is_mcp: bool = False,
    ) -> _Context:
        """Execute one hook and validate its result before returning to the caller."""
        if isinstance(self.function, PythonFunction):
            if isinstance(ctx, ChatHookContext):
                self._validate_context(ChatHookContext, "chat")
            else:
                self._validate_context(ToolHookContext, "tool")
            updated = self.function(ctx)
        elif isinstance(ctx, ChatHookContext):
            updated = self._call_java_chat(ctx, resources)
        else:
            updated = self._call_java_tool(ctx, signature, is_mcp=is_mcp)
        self._validate_output(ctx, updated)
        return updated

    @staticmethod
    def _validate_output(context: _Context, updated: _Context) -> None:
        """Check identity, result type and the operations allowed at this stage."""
        if isinstance(context, ChatHookContext):
            if (
                not isinstance(updated, ChatHookContext)
                or not isinstance(updated.request, ChatCallRequest)
                or updated.request.model_name != context.request.model_name
                or (
                    updated.result is not None
                    and not isinstance(updated.result, ChatResult)
                )
            ):
                msg = "Hook returned an invalid chat context"
                raise HookExecutionError(msg)
        elif (
            not isinstance(updated, ToolHookContext)
            or not isinstance(updated.request, ToolCallRequest)
            or updated.request.tool_name != context.request.tool_name
            or (
                updated.result is not None
                and not isinstance(updated.result, ToolResponse)
            )
        ):
            msg = "Hook returned an invalid tool context"
            raise HookExecutionError(msg)
        if updated._rejection is not None and (
            not isinstance(updated._rejection, str) or updated.result is not None
        ):
            msg = "Hook returned an invalid rejection"
            raise HookExecutionError(msg)
        if context.result is not None and (
            updated.result is None
            or updated.request is not context.request
            or updated._rejection is not None
        ):
            msg = "A post-hook may only replace the result"
            raise HookExecutionError(msg)

    def _call_java_chat(self, ctx: ChatHookContext, resources: Any) -> ChatHookContext:
        from flink_agents.plan.chat.hook_context_codec import (
            decode_context,
            encode_context,
        )

        fn = self.function
        data = self._chat_adapter(resources).invokeJavaChatHook(
            fn.qualname, fn.method_name, fn.parameter_types, encode_context(ctx)
        )
        updated = decode_context(
            data, lambda name: resources.get_resource(name, ResourceType.TOOL)
        )
        if ctx.result is not None:
            return _ChatHookContext(ctx.request, updated.result)
        return updated

    def _call_java_tool(
        self, ctx: ToolHookContext, signature: inspect.Signature | None, *, is_mcp: bool
    ) -> ToolHookContext:
        adapter = self._require_java_resource_adapter()
        fn = self.function
        positional_only = (
            tuple(
                p for p in signature.parameters.values() if p.kind is p.POSITIONAL_ONLY
            )
            if signature is not None
            else ()
        )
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
        call_args = ctx.request.args
        is_mcp_dict = is_mcp and bool(call_args)
        if is_mcp_dict:
            if kwargs or len(call_args) != 1 or not isinstance(call_args[0], dict):
                raise ValueError(_NAMED_PARAMETERS_REQUIRED)
            kwargs = call_args[0]
        elif call_args:
            if signature is None:
                raise ValueError(_NAMED_PARAMETERS_REQUIRED)
            # Bind only positional values: later pre-hooks can consume extra keywords.
            bound = signature.bind_partial(*call_args)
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
        if is_mcp_dict:
            # Keep MCP payload keys separate from the server method's parameters.
            args.append(updated)
            updated = {}
        next_context = decode_tool_hook_context(data, tuple(args), updated)
        if ctx.result is not None:
            return ctx.with_result(next_context.result)
        return next_context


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


def decode_tool_hook_context(
    data: dict, args: tuple = (), kwargs: dict | None = None
) -> ToolHookContext:
    """Restore a context, including positional arguments for a Python tool."""
    request = ToolCallRequest(
        data["name"], args, data["kwargs"] if kwargs is None else kwargs
    )
    ctx = _ToolHookContext(request)
    if "result" in data:
        ctx = ctx.with_result(_decode_java_tool_result(data["result"]))
    if "rejection" in data:
        ctx = ctx.reject(data["rejection"])
    return ctx
