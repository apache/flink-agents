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
"""Ordered chat hooks, independent of the model setup and its lifetime."""

from __future__ import annotations

from abc import ABC, abstractmethod
from copy import deepcopy
from dataclasses import dataclass, replace
from typing import TYPE_CHECKING, Callable

from flink_agentic_streams.api.hooks import (
    CallRejectedError,
    ChatCallRequest,
    ChatHookContext,
    HookExecutionError,
)
from flink_agentic_streams.plan.exceptions import (
    raise_if_framework_fault_or_cancellation,
)
from flink_agentic_streams.plan.hooks import (
    _ChatHookContext,
    _copy_json_arguments,
    _validate_hook_output,
)

if TYPE_CHECKING:
    from flink_agentic_streams.api.chat_result import ChatResult
    from flink_agentic_streams.api.runner_context import RunnerContext

_ChatHook = Callable[[ChatHookContext], ChatHookContext]


class ChatHookProvider(ABC):
    """Runtime access to chat hooks in the active agent scope."""

    @abstractmethod
    def get_chat_hooks(self, setup_name: str) -> ChatHookChain:
        """Resolve a setup's chain on the mailbox thread."""


def _snapshot(request: ChatCallRequest) -> ChatCallRequest:
    try:
        args = request.arguments
        return ChatCallRequest(
            request.setup_name,
            replace(
                args,
                messages=deepcopy(args.messages),
                model_params=_copy_json_arguments(dict(args.model_params)),
            ),
            request.output_schema,
            tools_allowed=request.tools_allowed,
        )
    except Exception as error:
        raise_if_framework_fault_or_cancellation(error)
        msg = "Cannot snapshot chat hook request"
        raise HookExecutionError(msg) from error


def _apply(hook: _ChatHook, context: _ChatHookContext) -> None:
    try:
        _validate_hook_output(context, hook(context))
    except HookExecutionError:
        raise
    except Exception as error:
        raise_if_framework_fault_or_cancellation(error)
        msg = f"Hook failed for model {context.request.setup_name}"
        raise HookExecutionError(msg) from error


@dataclass(frozen=True)
class ChatHookChain:
    """Resolved hooks shared by attempts, with no mutable invocation state."""

    pre: tuple[_ChatHook, ...] = ()
    post: tuple[_ChatHook, ...] = ()

    @staticmethod
    def resolve(ctx: RunnerContext, setup_name: str) -> ChatHookChain:
        """Look up the chain when the context supports scoped hooks."""
        if isinstance(ctx, ChatHookProvider):
            return ctx.get_chat_hooks(setup_name)
        return EMPTY_CHAT_HOOKS

    def run_pre(self, request: ChatCallRequest) -> ChatHookContext:
        """A supplied message skips provider calls and continues to post-hooks."""
        context = _ChatHookContext(_snapshot(request) if self.pre else request)
        for hook in self.pre:
            _apply(hook, context)
            if context._rejection is not None:
                raise CallRejectedError(context._rejection)
            if context._result is not None:
                break
        if self.pre or self.post:
            try:
                _copy_json_arguments(dict(context.request.arguments.model_params))
            except ValueError as error:
                msg = "Chat hooks require JSON model parameters"
                raise HookExecutionError(msg) from error
        return context

    def run_post(self, request: ChatCallRequest, result: ChatResult) -> ChatResult:
        """Only the response flows between post-hooks."""
        for hook in self.post:
            context = _ChatHookContext(_snapshot(request), result)
            _apply(hook, context)
            result = context._result
        return result


EMPTY_CHAT_HOOKS = ChatHookChain()
