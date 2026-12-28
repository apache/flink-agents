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
"""Declare agent actions and resources.

Resource declarations on an Agent require ``@staticmethod``. The resource
decorator can appear above or below it. For instance-specific resources,
use ``add_resource()`` in ``__init__``.
"""

from dataclasses import dataclass
from typing import Annotated, Callable

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.function import Function
from flink_agentic_streams.api.hooks import _hook_names
from flink_agentic_streams.api.stability import (
    Experimental,
    experimental,
    internal,
    stable,
)
from flink_agentic_streams.api.tools.tool_parameter_injection import (
    InjectedArg,
    normalize_injected_args,
    validate_injected_arg_names,
)


@internal
@dataclass(frozen=True)
class ActionDeclaration:
    """Immutable action declaration produced by applying ``action`` to a descriptor.

    Applying ``action`` to a cross-language :class:`Function` descriptor returns
    this wrapper instead of mutating the descriptor, so a descriptor shared by
    multiple declarations keeps each declaration's trigger conditions and name
    separate.

    Attributes:
    ----------
    trigger_conditions : tuple[str, ...]
        Raw event-type names or Boolean condition expressions.
    func : Function
        The api-layer executable descriptor dispatched for this action.
    name : str | None
        Optional action name override; ``None`` means use the attribute name.
    """

    trigger_conditions: tuple[str, ...]
    func: Function
    name: str | None = None


@stable(since=V1_0_0)
def action(
    *trigger_conditions: str,
    name: str | None = None,
) -> Callable:
    """Mark a function or a cross-language descriptor as an agent action.

    Two declaration forms, mirroring Java's ``@Action`` on a method or a field:

    * Native — decorate a callable; the decorated function is the action body::

          @action(EventType.InputEvent)
          @staticmethod
          def handle(event: Event, ctx: RunnerContext) -> None: ...

    * Cross-language — apply to a :class:`Function` descriptor; the decorated
      attribute is the executable target, so no placeholder body is needed::

          handle = action(EventType.InputEvent)(
              JavaFunction.for_action("com.example.Handlers", "handle")
          )

    Each trigger condition is an event-type name or Boolean condition
    expression. Multiple conditions combine with OR semantics. To combine an
    event type and an attribute predicate with AND, place both in one
    expression, such as ``type == EventType.InputEvent && score > 5``.
    Expression validation occurs when the plan is applied.

    Parameters
    ----------
    trigger_conditions : str
        Raw event-type names or Boolean condition expressions.
    name : str, optional
        Action name override. An empty string or ``None`` falls back to the
        decorated member's attribute name (mirroring Java's ``@Action.name``).

    Returns:
    -------
    Callable
        Decorator that, for a callable target, returns the tagged function, and
        for a :class:`Function` descriptor target, returns an immutable
        :class:`ActionDeclaration`.

    Raises:
    ------
    TypeError
        If a trigger condition is not a string, or the decorated object is
        neither a callable nor an api-layer :class:`Function` descriptor.
    """
    for entry in trigger_conditions:
        if not isinstance(entry, str):
            msg = f"action trigger condition must be a string, got {entry!r}"
            raise TypeError(msg)

    # Mirror Java's resolveActionName: an empty-string override means "no
    # override" (a Java annotation cannot distinguish its "" default from an
    # explicit ""), so the action falls back to its attribute name.
    if name == "":
        name = None

    def decorator(target: Callable | Function) -> Callable | ActionDeclaration:
        if isinstance(target, Function):
            return ActionDeclaration(
                trigger_conditions=trigger_conditions,
                func=target,
                name=name,
            )
        if not callable(target):
            msg = (
                f"action() must decorate a callable or an api-layer Function "
                f"descriptor, got {type(target).__name__}"
            )
            raise TypeError(msg)
        target._trigger_conditions = trigger_conditions
        if name is not None:
            target._action_name = name
        return target

    return decorator


@stable(since=V1_0_0)
def chat_model_connection(func: Callable) -> Callable:
    """Decorator for marking a function declaring a chat model connection.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare a chat model
        connection.
    """
    func._is_chat_model_connection = True
    return func


@stable(since=V1_0_0)
def chat_model_setup(
    func: Callable | None = None,
    *,
    pre_hooks: Annotated[list[str] | None, Experimental(in_progress=True)] = None,
    post_hooks: Annotated[list[str] | None, Experimental(in_progress=True)] = None,
) -> Callable:
    """Declare a chat model setup with optional ordered hooks.

    Parameters
    ----------
    func : Callable, optional
        Setup declaration when used as a bare decorator.
    pre_hooks, post_hooks : list[str], optional
        Named hooks to run before and after each model attempt.
    """

    def decorate(target: Callable) -> Callable:
        target._is_chat_model_setup = True
        target._chat_hooks = (
            _hook_names(pre_hooks) if pre_hooks is not None else (),
            _hook_names(post_hooks) if post_hooks is not None else (),
        )
        return target

    return decorate(func) if func is not None else decorate


@experimental(since=V1_0_0)
def decision_model_connection(func: Callable) -> Callable:
    """Mark a function declaring a Python decision model connection."""
    func._is_decision_model_connection = True
    return func


@experimental(since=V1_0_0)
def decision_model_setup(func: Callable) -> Callable:
    """Mark a function declaring a Python decision model setup."""
    func._is_decision_model_setup = True
    return func


@stable(since=V1_0_0)
def embedding_model_connection(func: Callable) -> Callable:
    """Decorator for marking a function declaring an embedding model connection.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare an embedding model
        connection.
    """
    func._is_embedding_model_connection = True
    return func


@stable(since=V1_0_0)
def embedding_model_setup(func: Callable) -> Callable:
    """Decorator for marking a function declaring an embedding model setup.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare an embedding model.
    """
    func._is_embedding_model_setup = True
    return func


@stable(since=V1_0_0)
def tool(
    func: Callable | None = None,
    *,
    pre_hooks: Annotated[list[str] | None, Experimental(since=V1_0_0)] = None,
    post_hooks: Annotated[list[str] | None, Experimental(since=V1_0_0)] = None,
    injected_args: Annotated[
        dict[str, InjectedArg | dict] | None, Experimental(since=V1_0_0)
    ] = None,
) -> Callable:
    """Decorator for marking a function declaring a tool.

    Parameters
    ----------
    func : Callable
        Function to be decorated.
    pre_hooks, post_hooks : list[str], optional
        Named hooks to run in order before and after a call to this agent tool.
    injected_args : dict, optional
        Mapping from parameter name to its framework-owned value source.
        These arguments are hidden from the model-facing tool schema.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare a tool.
    """
    injected = normalize_injected_args(injected_args)

    def decorator(target: Callable) -> Callable:
        validate_injected_arg_names(target, injected)
        target._tool_hooks = (
            _hook_names(pre_hooks) if pre_hooks is not None else (),
            _hook_names(post_hooks) if post_hooks is not None else (),
        )
        target._is_tool = True
        target._injected_args = injected
        return target

    if func is not None:
        return decorator(func)
    return decorator


@stable(since=V1_0_0)
def prompt(func: Callable) -> Callable:
    """Decorator for marking a function declaring a prompt.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare a prompt.
    """
    func._is_prompt = True
    return func


@experimental(since=V1_0_0)
def hook(func: Callable) -> Callable:
    """Declare a named hook resource on an agent static method."""
    func._is_hook = True
    return func


@stable(since=V1_0_0)
def mcp_server(func: Callable) -> Callable:
    """Decorator for marking a function declaring a MCP server.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare a MCP server.
    """
    func._is_mcp_server = True
    return func


@stable(since=V1_0_0)
def vector_store(func: Callable) -> Callable:
    """Decorator for marking a function declaring a vector store.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare a vector store.
    """
    func._is_vector_store = True
    return func


@experimental(since=V1_0_0)
def media_model_connection(func: Callable) -> Callable:
    """Decorator for marking a function declaring a media model connection.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function marking the target as a media model connection.
    """
    func._is_media_model_connection = True
    return func


@experimental(since=V1_0_0)
def media_model_setup(func: Callable) -> Callable:
    """Decorator for marking a function declaring a media model setup.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function marking the target as a media model setup.
    """
    func._is_media_model_setup = True
    return func


@experimental(since=V1_0_0)
def rerank_model_connection(func: Callable) -> Callable:
    """Declare a shared rerank model connection."""
    func._is_rerank_model_connection = True
    return func


@experimental(since=V1_0_0)
def rerank_model_setup(func: Callable) -> Callable:
    """Declare a named rerank setup that references a connection."""
    func._is_rerank_model_setup = True
    return func


@stable(since=V1_0_0)
def skills(func: Callable) -> Callable:
    """Decorator for marking a function declaring skills.

    Parameters
    ----------
    func : Callable
        Function to be decorated.

    Returns:
    -------
    Callable
        Decorator function that marks the target function declare skills.
    """
    func._is_skills = True
    return func
