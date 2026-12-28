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
"""Per-chat budgets through public Python APIs in a local Flink job."""

from datetime import timedelta
from time import sleep
from typing import Any, Sequence

import pytest
from pyflink.common import Configuration
from pyflink.datastream import StreamExecutionEnvironment

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import ChatMessage, ToolCallBlock
from flink_agentic_streams.api.chat_result import ChatResult, TokenUsage
from flink_agentic_streams.api.core_options import AgentExecutionOptions
from flink_agentic_streams.api.decorators import action, chat_model_setup, tool
from flink_agentic_streams.api.events.chat_event import ChatResponseError
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.execution_environment import AgentsExecutionEnvironment
from flink_agentic_streams.api.react_loop_budget import ReActLoopBudget
from flink_agentic_streams.api.resource import ResourceDescriptor
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.e2e_tests.e2e_tests_integration.chat_call_test import Model
from flink_agentic_streams.e2e_tests.e2e_tests_integration.internal_subagent_test import (
    InputKeySelector,
)


class BudgetModel(Model):
    """Always request a tool until the framework disables tools."""

    def chat(self, messages: Sequence[ChatMessage], **kwargs: Any) -> ChatResult:
        if kwargs.get("tools") == []:
            assert "Do not call tools" in messages[-1].text
            assert any(message.role.value == "tool" for message in messages)
            return ChatResult(message=ChatMessage.assistant("closed"))
        if messages[-1].text == "hello:time":
            sleep(11)
        return ChatResult(
            message=ChatMessage.assistant(
                [ToolCallBlock(call_id="echo", name="echo", input={})]
            ),
            usage=TokenUsage(prompt_tokens=3, completion_tokens=2),
        )


class BudgetAgent(Agent):
    @chat_model_setup
    @staticmethod
    def model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=f"{BudgetModel.__module__}.BudgetModel",
            model="fake",
            connection="unused",
            tools=["echo"],
        )

    @tool
    @staticmethod
    def echo() -> str:
        return "tool result"

    @action(InputEvent.EVENT_TYPE)
    @staticmethod
    async def run(event: Event, ctx: RunnerContext) -> None:
        mode, limit = event.input.split(":")
        budget = ReActLoopBudget(
            max_turns=1 if limit == "turn" else None,
            max_tokens=5 if limit == "token" else None,
            max_time=timedelta(seconds=10 if limit == "time" else 60),
            mode=mode,
        )
        try:
            result = await ctx.chat(
                "model", [ChatMessage.user(f"hello:{limit}")], budget=budget
            )
            output = result.text
        except ChatResponseError as error:
            output = str(error)
        ctx.send_event(OutputEvent(output={"case": event.input, "result": output}))


@pytest.mark.parametrize(
    "cases",
    [
        ("SOFT:turn", "HARD:turn", "SOFT:token", "HARD:token"),
        ("SOFT:time",),
        ("HARD:time",),
    ],
    ids=["turn-and-token", "soft-time", "hard-time"],
)
def test_python_budget_job(cases: tuple[str, ...]) -> None:
    config = Configuration()
    config.set_string("restart-strategy.type", "disable")
    env = StreamExecutionEnvironment.get_execution_environment(config)
    env.set_parallelism(1)
    agents = AgentsExecutionEnvironment.get_execution_environment(env=env)
    agents.get_config().set(AgentExecutionOptions.CHAT_ASYNC, False)
    agents.get_config().set(AgentExecutionOptions.TOOL_CALL_ASYNC, False)
    agents.get_config().set(AgentExecutionOptions.MODEL_MAX_RETRIES, 0)
    output = (
        agents.from_datastream(
            input=env.from_collection(list(cases)),
            key_selector=InputKeySelector(),
        )
        .apply(BudgetAgent())
        .to_datastream()
    )
    with output.execute_and_collect() as results:
        records = list(results)
    assert sorted(record["case"] for record in records) == sorted(cases)
    for record in records:
        mode, limit = record["case"].split(":")
        if mode == "SOFT":
            assert record["result"] == "closed"
        else:
            assert f"{limit.upper()}_BUDGET_EXCEEDED" in record["result"]
