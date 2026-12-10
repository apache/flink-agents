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
    ChatCallRequest,
    ChatHookContext,
    Hook,
    HookExecutionError,
)
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.exceptions import raise_if_framework_fault_or_cancellation


def snapshot_request(request: ChatCallRequest) -> ChatCallRequest:
    """Copy request data, retaining resource identities and schema types."""
    try:
        return ChatCallRequest(
            request.model_name,
            deepcopy(request.messages),
            deepcopy(request.prompt_args),
            deepcopy(request.model_params),
            None if request.tools is None else tuple(request.tools),
            deepcopy(request.output_schema),
        )
    except Exception as error:
        raise_if_framework_fault_or_cancellation(error)
        msg = "Cannot snapshot chat hook request"
        raise HookExecutionError(msg) from error


def validate_output(context: ChatHookContext, updated: ChatHookContext) -> None:
    """Validate identity and stage-specific operations after each hook."""
    if (
        not isinstance(updated, ChatHookContext)
        or not isinstance(updated.request, ChatCallRequest)
        or updated.request.model_name != context.request.model_name
        or (updated.result is not None and not isinstance(updated.result, ChatResult))
        or (
            context.result is not None
            and (
                updated.result is None
                or updated.request is not context.request
                or updated._rejection is not None
            )
        )
        or (
            updated._rejection is not None
            and (not isinstance(updated._rejection, str) or updated.result is not None)
        )
    ):
        msg = "Hook returned an invalid chat context"
        raise HookExecutionError(msg)


def resolve_hook(function: Callable) -> Callable:
    """Resolve a synchronous hook accepting the chat context."""
    if not issubclass(ChatHookContext, Hook._context_type(function)):
        msg = "Incompatible context type for chat hook"
        raise TypeError(msg)

    def apply(context: ChatHookContext) -> ChatHookContext:
        updated = function(context)
        validate_output(context, updated)
        return updated

    return apply


class HookedChatModelSetup(BaseChatModelSetup):
    """Delegate setup behavior and lifecycle ownership to the cached resource.

    Attribute reads are forwarded so provider-specific fields and overridden
    preparation/capability methods remain visible to the routing machinery.
    """

    _delegate: BaseChatModelSetup
    _target: str
    _pre: tuple
    _post: tuple

    def __init__(
        self, target: str, delegate: BaseChatModelSetup, pre: tuple, post: tuple
    ) -> None:
        """Create a view of an already initialized setup."""
        # Do not run provider validation or initialize resources a second time.
        super().__init__(connection="hook-view", model="hook-view")
        object.__setattr__(self, "_delegate", delegate)
        object.__setattr__(self, "_target", target)
        object.__setattr__(self, "_pre", pre)
        object.__setattr__(self, "_post", post)

    def __getattribute__(self, name: str) -> Any:
        if name in {
            "chat",
            "open",
            "close",
            "_delegate",
            "_target",
            "_pre",
            "_post",
            "_apply",
        } or name.startswith("__"):
            return super().__getattribute__(name)
        try:
            delegate = super().__getattribute__("_delegate")
        except AttributeError:
            return super().__getattribute__(name)
        return getattr(delegate, name)

    @property
    def model_kwargs(self) -> dict:
        """Satisfy the setup interface; reads are delegated."""
        return self._delegate.model_kwargs

    def open(self) -> None:
        """The resource cache owns initialization."""

    def close(self) -> None:
        """The resource cache owns cleanup."""

    def _apply(self, hook: Callable, context: ChatHookContext) -> ChatHookContext:
        try:
            updated = hook(context)
            validate_output(context, updated)
        except HookExecutionError:
            raise
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            msg = f"Hook failed for model {self._target}"
            raise HookExecutionError(msg) from error
        else:
            return updated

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
        context = ChatHookContext(
            ChatCallRequest(
                self._target,
                messages,
                prompt_args,
                kwargs,
                tools,
                output_schema,
            )
        )
        for hook in self._pre:
            context = self._apply(hook, context)
            if context._rejection is not None:
                raise CallRejectedError(context._rejection)
            if context.result is not None:
                break
        request = context.request
        snapshot = snapshot_request(request) if self._post else None
        result = context.result
        if result is None:
            options = dict(request.model_params)
            # Preserve legacy setup overrides when optional inputs are absent.
            if request.tools is not None:
                options["tools"] = list(request.tools)
            if request.output_schema is not None:
                options["output_schema"] = request.output_schema
            result = self._delegate.chat(
                request.messages,
                prompt_args=request.prompt_args,
                **options,
            )
        if not isinstance(result, ChatResult):
            msg = "Chat model must return a ChatResult"
            raise TypeError(msg)
        for hook in self._post:
            context = ChatHookContext(snapshot_request(snapshot), result)
            result = self._apply(hook, context).result
        return result


def unwrap_chat_model(model: BaseChatModelSetup) -> BaseChatModelSetup:
    """Inspect bridge capabilities without changing the invocation target."""
    while isinstance(model, HookedChatModelSetup):
        model = model._delegate
    return model
