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
"""Fixtures exercised by the real Pemja chat hook tests."""

from dataclasses import replace
from typing import Any, Callable
from unittest.mock import MagicMock

from pydantic import Field

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_models.chat_model import BaseChatModelSetup
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.hooks import ChatHookContext
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agents.plan.function import JavaFunction
from flink_agents.plan.function_hook import FunctionHook


class RecordingSetup(BaseChatModelSetup):
    calls: list = Field(default_factory=list)
    closed: int = 0

    @property
    def model_kwargs(self) -> dict:
        return {"temperature": 0.1}

    def open(self) -> None:
        pass

    def close(self) -> None:
        self.closed += 1

    def chat(self, messages, prompt_args=None, **kwargs: Any) -> ChatResult:
        self.calls.append((messages, prompt_args, kwargs))
        return ChatResult(message=ChatMessage.assistant(messages[-1].text))

    def prepare_request_messages(self, messages, prompt_args=None):
        return [ChatMessage.system("prepared"), *messages]

    def will_apply_native_structured_output(self, schema) -> bool:
        return schema is not None


def before(ctx: ChatHookContext) -> ChatHookContext:
    assert ctx.request.model_name is None
    args = ctx.request.arguments
    return ctx.with_arguments(
        replace(
            args,
            messages=[ChatMessage.user(args.messages[0].text + "-python")],
        )
    )


def after(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.with_result(
        ChatResult(
            message=ChatMessage.assistant(ctx.result.text + "-python-post"),
            metadata={"source": "python"},
        )
    )


def add_tool(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.with_arguments(
        replace(ctx.request.arguments, tools=[MagicMock(spec=Tool)])
    )


def add_schema(ctx: ChatHookContext) -> ChatHookContext:
    schema = OutputSchema(output_schema=ChatMessage)
    return ctx.with_arguments(replace(ctx.request.arguments, output_schema=schema))


def copy_request(ctx: ChatHookContext) -> ChatHookContext:
    return replace(ctx, request=replace(ctx.request))


def reject(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.reject("python denied")


def broken(ctx: ChatHookContext) -> ChatHookContext:
    msg = "python hook failed"
    raise ValueError(msg)


def unchanged(ctx: ChatHookContext) -> ChatHookContext:
    return ctx


def cancelled(ctx: ChatHookContext) -> ChatHookContext:
    msg = "cancel hook"
    raise InterruptedError(msg)


def framework_fault(ctx: ChatHookContext) -> ChatHookContext:
    from flink_agents.plan.exceptions import UncapturableException

    raise UncapturableException(ValueError("framework failure"))


def run_java_hooks(adapter):
    def bind(name: str) -> Callable[[ChatHookContext], ChatHookContext]:
        function = JavaFunction(
            qualname="org.apache.flink.agents.resource.test.ChatHookBridgeTest",
            method_name=name,
            parameter_types=["org.apache.flink.agents.api.hooks.ChatHookContext"],
        )

        hook = FunctionHook(function=function)
        hook.set_java_resource_adapter(adapter)
        return hook.for_chat()

    model = RecordingSetup(connection="connection", model="fixture", calls=[])
    wrapped = HookedChatModelSetup(
        model,
        (bind("before"),),
        (bind("after"),),
    )
    result = wrapped.chat([ChatMessage.user("hello")], tools=[])
    return {"text": result.text, "metadata": result.metadata, "calls": len(model.calls)}
