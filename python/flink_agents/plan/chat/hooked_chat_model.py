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
"""Scoped, non-owning setup view that runs one hook chain per chat call."""

from copy import deepcopy
from typing import Any, Callable, Mapping, Sequence

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_models.chat_model import BaseChatModelSetup
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.hooks import (
    CallRejectedError,
    ChatCallArguments,
    ChatCallRequest,
    ChatHookContext,
    HookExecutionError,
)
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.exceptions import raise_if_framework_fault_or_cancellation
from flink_agents.plan.hooks import (
    _ChatHookContext,
    _copy_json_arguments,
    _validate_hook_output,
)


def snapshot_request(request: ChatCallRequest) -> ChatCallRequest:
    """Copy messages and JSON arguments for an isolated hook request."""
    try:
        args = request.arguments
        params = _copy_json_arguments(
            {
                "prompt_args": None
                if args.prompt_args is None
                else dict(args.prompt_args),
                "model_params": dict(args.model_params),
            }
        )
        return ChatCallRequest(
            request.model_name,
            ChatCallArguments(
                messages=deepcopy(args.messages),
                prompt_args=params["prompt_args"],
                model_params=params["model_params"],
            ),
        )
    except Exception as error:
        raise_if_framework_fault_or_cancellation(error)
        msg = "Cannot snapshot chat hook request"
        raise HookExecutionError(msg) from error


_LOCAL_STATE = frozenset({"_delegate", "_pre", "_post"})
_LOCAL_ATTRIBUTES = _LOCAL_STATE.union(
    {
        "chat",
        "open",
        "close",
        "_apply",
        "_validate_and_snapshot",
    }
)


def _delegate_for(view: BaseChatModelSetup, name: str) -> BaseChatModelSetup | None:
    if name in _LOCAL_ATTRIBUTES or name.startswith("__"):
        return None
    # The delegate is installed only after Pydantic initializes the view.
    return vars(view).get("_delegate")


class HookedChatModelSetup(BaseChatModelSetup):
    """Delegate setup behavior and lifecycle ownership to the cached resource.

    Reads and writes of setup attributes target the same provider instance.
    """

    _delegate: BaseChatModelSetup
    _pre: tuple
    _post: tuple

    def __init__(self, delegate: BaseChatModelSetup, pre: tuple, post: tuple) -> None:
        """Create a view of an already initialized setup."""
        # Do not run provider validation or initialize resources a second time.
        super().__init__(connection="hook-view", model="hook-view")
        self._delegate = delegate
        self._pre = pre
        self._post = post

    def __getattribute__(self, name: str) -> Any:
        delegate = _delegate_for(self, name)
        if delegate is None:
            return super().__getattribute__(name)
        return getattr(delegate, name)

    def __setattr__(self, name: str, value: Any) -> None:
        delegate = _delegate_for(self, name)
        if delegate is not None:
            setattr(delegate, name, value)
        elif name in _LOCAL_STATE:
            object.__setattr__(self, name, value)
        else:
            super().__setattr__(name, value)

    @property
    def model_kwargs(self) -> dict:
        """Satisfy the setup interface; reads are delegated."""
        return self._delegate.model_kwargs

    def open(self) -> None:
        """The resource cache owns initialization."""

    def close(self) -> None:
        """The resource cache owns cleanup."""

    def _validate_and_snapshot(
        self, request: ChatCallRequest
    ) -> ChatCallRequest | None:
        """Validate effective arguments and keep a snapshot only for post-hooks."""
        if not self._pre and not self._post:
            return None
        snapshot = snapshot_request(request)
        return snapshot if self._post else None

    @staticmethod
    def _apply(hook: Callable, context: ChatHookContext) -> None:
        try:
            pre = context.result is None
            _validate_hook_output(context, hook(context))
            if pre:
                # A pre-hook can mutate the mapping without replacing the arguments.
                context.request.arguments._validate_model_params()
        except HookExecutionError:
            raise
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            name = context.request.model_name
            msg = (
                "Chat hook failed" if name is None else f"Hook failed for model {name}"
            )
            raise HookExecutionError(msg) from error

    def chat(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None = None,
        *,
        tools: list[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Run hooks around exactly one delegated setup invocation."""
        if tools is not None and prompt_args is not None:
            msg = "prompt_args cannot be combined with tools"
            raise ValueError(msg)
        arguments = ChatCallArguments(messages, prompt_args, kwargs)
        request = ChatCallRequest(self._delegate.model, arguments)
        context = _ChatHookContext(snapshot_request(request) if self._pre else request)
        for hook in self._pre:
            self._apply(hook, context)
            if tools is not None and context.request.arguments.prompt_args is not None:
                msg = "Cannot set prompt arguments on a prepared chat request"
                raise HookExecutionError(msg)
            if context._rejection is not None:
                raise CallRejectedError(context._rejection)
            if context.result is not None:
                break
        snapshot = self._validate_and_snapshot(context.request)
        result = context.result
        if result is None:
            args = context.request.arguments
            options = dict(args.model_params)
            # Preserve legacy setup overrides when optional inputs are absent.
            if tools is not None:
                options["tools"] = tools
            if output_schema is not None:
                options["output_schema"] = output_schema
            result = self._delegate.chat(
                args.messages,
                prompt_args=args.prompt_args,
                **options,
            )
        if not isinstance(result, ChatResult):
            msg = "Chat model must return a ChatResult"
            raise TypeError(msg)
        for hook in self._post:
            context = _ChatHookContext(snapshot_request(snapshot), result)
            self._apply(hook, context)
            result = context.result
        return result


def unwrap_chat_model(model: BaseChatModelSetup) -> BaseChatModelSetup:
    """Inspect bridge capabilities without changing the invocation target."""
    while isinstance(model, HookedChatModelSetup):
        model = model._delegate
    return model
