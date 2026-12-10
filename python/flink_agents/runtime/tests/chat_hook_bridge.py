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

from copy import copy
from dataclasses import replace
from typing import Any, Callable
from unittest.mock import MagicMock

from pydantic import Field

from flink_agents.api.agents.agent import Agent
from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_models.chat_model import BaseChatModelSetup
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.function import JavaFunction as ApiJavaFunction
from flink_agents.api.hooks import (
    ChatHookContext,
    ChatHookPoint,
    Hook,
    HookTarget,
    ToolHookContext,
)
from flink_agents.api.resource import ResourceDescriptor, ResourceType
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.function import JavaFunction
from flink_agents.plan.hook import Hook as PlanHook

_JAVA_CHAT_HOOK_CONTEXT = "org.apache.flink.agents.api.hooks.ChatHookContext"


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
    return ctx.replace_arguments(
        replace(
            args,
            messages=[ChatMessage.user(args.messages[0].text + "-python")],
        )
    )


def after(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.set_result(
        ChatResult(
            message=ChatMessage.assistant(ctx.result.text + "-python-post"),
            metadata={"source": "python"},
        )
    )


def copy_context(ctx: ChatHookContext) -> ChatHookContext:
    return copy(ctx)


def reject(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.reject_chat_call("python denied")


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


def tool_post(ctx: ToolHookContext) -> ToolHookContext:
    return ctx


def invalid_java_hook_plan(class_name: str) -> str:
    model = ResourceDescriptor(
        clazz=f"{__name__}.RecordingSetup", connection="connection", model="fixture"
    )
    agent = Agent().add_resource("model", ResourceType.CHAT_MODEL, model)
    fn = ApiJavaFunction(
        qualname=class_name,
        method_name="missing",
        parameter_types=[_JAVA_CHAT_HOOK_CONTEXT],
    )
    agent.add_resource("audit", ResourceType.HOOK, Hook(func=fn))
    agent.add_hooks(
        HookTarget.chat_models(["model"]),
        hook_point=ChatHookPoint.POST_CHAT,
        hooks=["audit"],
    )
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    return plan.model_dump_json(serialize_as_any=True)


def run_java_hooks(adapter):
    def bind(name: str) -> Callable[[ChatHookContext], ChatHookContext]:
        function = JavaFunction(
            qualname="org.apache.flink.agents.resource.test.ChatHookBridgeTest",
            method_name=name,
            parameter_types=[_JAVA_CHAT_HOOK_CONTEXT],
        )

        hook = PlanHook(function=function)
        hook.set_java_resource_adapter(adapter)
        return hook.for_chat()

    model = RecordingSetup(connection="connection", model="fixture", calls=[])
    wrapped = HookedChatModelSetup(
        model,
        (bind("before"),),
        (bind("after"),),
    )
    tools = [MagicMock(spec=Tool)]
    schema = OutputSchema(output_schema=ChatMessage)
    result = wrapped.chat(
        [ChatMessage.user("hello")], tools=tools, output_schema=schema
    )
    options = model.calls[0][2]
    assert options["tools"] is tools
    assert options["output_schema"] is schema
    return {"text": result.text, "metadata": result.metadata, "calls": len(model.calls)}
