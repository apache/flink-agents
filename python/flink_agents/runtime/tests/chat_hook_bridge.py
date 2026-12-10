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
from typing import Any

from pydantic import Field

from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_models.chat_model import BaseChatModelSetup
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.function import JavaFunction
from flink_agents.api.hooks import ChatHookContext
from flink_agents.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agents.runtime.chat_hooks import java_chat_hook
from flink_agents.runtime.resource_cache import ResourceCache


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
    return ctx.with_request(
        replace(
            ctx.request,
            messages=[ChatMessage.user(ctx.request.messages[0].text + "-python")],
        )
    )


def after(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.with_result(
        ChatResult(
            message=ChatMessage.assistant(ctx.result.text + "-python-post"),
            metadata={"source": "python"},
        )
    )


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
    cache = ResourceCache({})

    def fn(name) -> JavaFunction:
        return JavaFunction(
            qualname="org.apache.flink.agents.resource.test.ChatHookBridgeTest",
            method_name=name,
            parameter_types=["org.apache.flink.agents.api.hooks.ChatHookContext"],
        )

    model = RecordingSetup(connection="connection", model="fixture", calls=[])
    wrapped = HookedChatModelSetup(
        "model",
        model,
        (java_chat_hook(adapter, fn("before"), cache),),
        (java_chat_hook(adapter, fn("after"), cache),),
    )
    result = wrapped.chat([ChatMessage.user("hello")], tools=[])
    return {"text": result.text, "metadata": result.metadata, "calls": len(model.calls)}
