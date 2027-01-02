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
"""A scoped view of an initialized chat model setup."""

from __future__ import annotations

from typing import TYPE_CHECKING, Any

from flink_agentic_streams.api.chat_models.chat_model import (
    _EMPTY_PROMPT_ARGS,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.hooks import (
    ChatCallArguments,
    ChatCallRequest,
    HookExecutionError,
)
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.skills import LOAD_SKILL_TOOL
from flink_agentic_streams.plan.chat.chat_hook_chain import _snapshot
from flink_agentic_streams.plan.hooks import _copy_json_arguments
from flink_agentic_streams.plan.resource.java.java_chat_model import JavaChatModelSetup

if TYPE_CHECKING:
    from collections.abc import Mapping, Sequence

    from flink_agentic_streams.api.agents.types import OutputSchema
    from flink_agentic_streams.api.chat_message import ChatMessage
    from flink_agentic_streams.api.hooks import ChatHookContext
    from flink_agentic_streams.api.tools.tool import Tool
    from flink_agentic_streams.plan.chat.chat_hook_chain import ChatHookChain
    from flink_agentic_streams.plan.chat.chat_tool_resolver import ChatToolResolver


def _model_params(
    model_name: str | None, model_params: Mapping[str, Any]
) -> dict[str, Any]:
    try:
        params = _copy_json_arguments(dict(model_params))
    except ValueError as error:
        msg = "Chat hooks require JSON model parameters"
        raise HookExecutionError(msg) from error
    if model_name is not None:
        params["model"] = model_name
    return params


def is_java_chat_model(setup: BaseChatModelSetup) -> bool:
    """Retain the execution restrictions of a wrapped Java setup."""
    if isinstance(setup, HookedChatModelSetup):
        setup = setup._delegate
    return isinstance(setup, JavaChatModelSetup)


_LOCAL_STATE = frozenset({"_delegate", "_hooks", "_resolver", "_setup_name"})
_LOCAL_ATTRIBUTES = _LOCAL_STATE.union(
    {
        "chat",
        "open",
        "close",
        "_run_pre",
        "_prepare_tools",
        "_resolve_selected_tools",
        "_call_provider",
        "_has_post_hooks",
        "_snapshot_for_post",
        "_run_post",
        "_call_for_conversion",
    }
)


def _delegate_for(view: BaseChatModelSetup, name: str) -> BaseChatModelSetup | None:
    if name in _LOCAL_ATTRIBUTES or name.startswith("__"):
        return None
    # The delegate is installed only after Pydantic initializes the view.
    return vars(view).get("_delegate")


def call_with_tools(
    setup: BaseChatModelSetup,
    messages: Sequence[ChatMessage],
    selected: Sequence[str],
    tools: list[Tool],
    params: dict[str, Any],
    schema: OutputSchema | None,
    schema_instruction: str | None,
) -> ChatResult:
    """Apply framework instructions using the final tool selection."""
    prepared = setup.inject_framework_instructions(
        messages, schema_instruction, include_skills=LOAD_SKILL_TOOL in selected
    )
    return setup.chat(
        prepared, prompt_args=None, tools=tools, output_schema=schema, **params
    )


class _WrapperConfiguration(BaseChatModelSetupConfiguration):
    MODEL = ResourceOption("model", str, required=True)


class HookedChatModelSetup(BaseChatModelSetup):
    """Delegate setup attributes and keep hook state local to each call."""

    _setup_configuration = _WrapperConfiguration
    _delegate: BaseChatModelSetup
    _hooks: ChatHookChain
    _resolver: ChatToolResolver
    _setup_name: str

    def __init__(
        self,
        name: str,
        delegate: BaseChatModelSetup,
        hooks: ChatHookChain,
        resolver: ChatToolResolver,
    ) -> None:
        """Wrap a setup owned by the resource cache."""
        super().__init__(connection="hook-view", model="hook-view")
        self._setup_name = name
        self._delegate = delegate
        self._hooks = hooks
        self._resolver = resolver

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
        """Return the provider's configured defaults."""
        return self._delegate.model_kwargs

    def open(self) -> None:
        """The resource cache owns initialization."""

    def close(self) -> None:
        """The resource cache owns cleanup."""

    def _run_pre(
        self,
        rendered: Sequence[ChatMessage],
        names: Sequence[str],
        params: dict[str, Any],
        schema: OutputSchema | None,
        *,
        tools_allowed: bool,
    ) -> ChatHookContext:
        model = params.pop("model", None)
        args = ChatCallArguments(
            rendered,
            model_name=self.model if model is None else model,
            tool_names=names,
            model_params=params,
        )
        context = self._hooks.run_pre(
            ChatCallRequest(self._setup_name, args, schema, tools_allowed=tools_allowed)
        )
        self._resolver.validate_additions(
            args.tool_names, context.request.arguments.tool_names
        )
        return context

    def _has_post_hooks(self) -> bool:
        return bool(self._hooks.post)

    def _snapshot_for_post(self, request: ChatCallRequest) -> ChatCallRequest:
        return _snapshot(request) if self._has_post_hooks() else request

    def _run_post(self, request: ChatCallRequest, result: ChatResult) -> ChatResult:
        return self._hooks.run_post(request, result)

    def _prepare_tools(self, selected: Sequence[str]) -> list[Tool]:
        return self._resolver.prepare(self._delegate, selected)

    def _resolve_selected_tools(self, selected: Sequence[str]) -> list[Tool]:
        """Resolve tools for quality checks in the same scope as the call."""
        return self._resolver.resolve(self._delegate, selected)

    def _call_provider(
        self,
        args: ChatCallArguments,
        tools: list[Tool],
        params: dict[str, Any],
        closing: ChatMessage | None,
        schema: OutputSchema | None,
        schema_instruction: str | None,
    ) -> ChatResult:
        messages = list(args.messages)
        selected = list(args.tool_names)
        if closing is not None:
            messages.append(closing)
        if isinstance(self._delegate, JavaChatModelSetup):
            if schema is not None:
                msg = "An output schema cannot cross the Java setup bridge"
                raise ValueError(msg)
            return self._delegate.chat_with_tool_names(
                messages,
                selected,
                params,
                schema_instruction,
                self._resolver.java_adapter,
            )
        return call_with_tools(
            self._delegate,
            messages,
            selected,
            tools,
            params,
            schema,
            schema_instruction,
        )

    def _call_for_conversion(
        self,
        messages: Sequence[ChatMessage],
        model_name: str | None,
        overrides: Mapping[str, Any],
        schema: OutputSchema,
    ) -> ChatResult:
        # Continue the same attempt without tools or a second pre-hook pass.
        return self._delegate.chat(
            messages,
            prompt_args=None,
            tools=[],
            output_schema=schema,
            **_model_params(model_name, overrides),
        )

    def chat(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None = _EMPTY_PROMPT_ARGS,
        *,
        tools: list[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        schema_instruction: str | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Run the setup's hooks once on the calling thread."""
        if prompt_args is not None:
            messages = self.render_prompt(messages, prompt_args)
        if tools is None:
            names = self.get_tool_names()
        else:
            names = [tool.name for tool in tools]
        context = self._run_pre(
            messages,
            names,
            kwargs,
            output_schema,
            tools_allowed=tools is None or bool(tools),
        )
        request = context.request
        args = request.arguments
        params = _model_params(args.model_name, args.model_params)
        result = context.result
        if result is None:
            request = self._snapshot_for_post(request)
            if tools is None:
                selected = self._prepare_tools(args.tool_names)
                result = self._call_provider(
                    args, selected, params, None, output_schema, schema_instruction
                )
            else:
                selected = self._resolver.resolve_explicit(tools, args.tool_names)
                result = self._delegate.chat(
                    list(args.messages),
                    prompt_args=None,
                    schema_instruction=schema_instruction,
                    tools=selected,
                    output_schema=output_schema,
                    **params,
                )
        if not isinstance(result, ChatResult):
            msg = "Chat model must return a ChatResult"
            raise TypeError(msg)
        return self._run_post(request, result)
