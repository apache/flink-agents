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
"""Tool requests sent by an application, with and without a chat, in a real job.

Issue #1694. The built-in chat Action must ignore the response to a request that an
application sent directly, while a chat running in the same job still finishes with
its own tool results only. Runs through a Flink operator and the Pemja bridge with a
deterministic model and no external service.
"""

import os
import sysconfig
from pathlib import Path
from typing import Any, Sequence

from pyflink.common import Configuration, Encoder
from pyflink.common.typeinfo import Types
from pyflink.datastream import StreamExecutionEnvironment
from pyflink.datastream.connectors.file_system import StreamingFileSink

from flink_agents.api.agents.agent import Agent
from flink_agents.api.chat_message import (
    ChatMessage,
    MessageRole,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agents.api.chat_models.chat_model import BaseChatModelSetup
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.decorators import action, tool
from flink_agents.api.events.chat_event import ChatRequestEvent, ChatResponseEvent
from flink_agents.api.events.event import Event, InputEvent, OutputEvent
from flink_agents.api.events.tool_event import ToolRequestEvent, ToolResponseEvent
from flink_agents.api.execution_environment import AgentsExecutionEnvironment
from flink_agents.api.resource import ResourceDescriptor, ResourceType
from flink_agents.api.runner_context import RunnerContext
from flink_agents.e2e_tests.e2e_tests_integration.internal_subagent_test import (
    InputKeySelector,
)


class Model(BaseChatModelSetup):
    """Asks for the echo tool once, then reports what it was shown."""

    def open(self) -> None:
        """Resolve tools without opening an external connection."""
        self.tools = [
            self.resource_context.get_resource(name, ResourceType.TOOL)
            for name in self.tools
        ]

    @property
    def model_kwargs(self) -> dict[str, Any]:
        """Return no provider options."""
        return {}

    def chat(self, messages: Sequence[ChatMessage], **kwargs: Any) -> ChatResult:
        """Return a tool call, or the number of messages and the tool result seen."""
        if messages[-1].role == MessageRole.TOOL:
            tool_result = messages[-1].blocks[0]
            assert isinstance(tool_result, ToolResultBlock)
            text = tool_result.blocks[0]
            assert isinstance(text, TextBlock)
            return ChatResult(
                message=ChatMessage.assistant(f"answer:{len(messages)}:{text.text}")
            )
        return ChatResult(
            message=ChatMessage.assistant(
                [
                    ToolCallBlock(
                        call_id="chat-call", name="echo", input={"value": "chat"}
                    )
                ]
            )
        )


class StandaloneToolAgent(Agent):
    """Sends tool requests with and without a chat, and reports every response."""

    @tool
    @staticmethod
    def echo(value: str) -> str:
        """Echo the supplied value.

        Parameters
        ----------
        value : str
            The value to echo.
        """
        return f"echo:{value}"

    @tool
    @staticmethod
    def boom(value: str) -> str:
        """Always fail.

        Parameters
        ----------
        value : str
            Ignored.
        """
        msg = "boom failed"
        raise RuntimeError(msg)

    @action(InputEvent.EVENT_TYPE)
    @staticmethod
    def start(event: Event, ctx: RunnerContext) -> None:
        """Send a direct request, and for "mixed" a chat request as well."""
        mode = InputEvent.from_event(event).input
        if mode == "mixed":
            chat = ChatRequestEvent(model="model", messages=[ChatMessage.user("go")])
            ctx.short_term_memory.set("chat_request_id", str(chat.id))
            ctx.send_event(chat)
        if mode == "batch":
            ctx.send_event(
                ToolRequestEvent(
                    tool_calls=[
                        ToolCallBlock(call_id=f"b{i}", name=name, input={"value": v})
                        for i, (name, v) in enumerate(
                            [
                                ("echo", "one"),
                                ("missing", "two"),
                                ("boom", "three"),
                                ("echo", "four"),
                            ],
                            start=1,
                        )
                    ]
                )
            )
            return
        tool_name = "missing" if mode == "failing" else "echo"
        ctx.send_event(
            ToolRequestEvent(
                tool_calls=[
                    ToolCallBlock(
                        call_id="direct-call",
                        name=tool_name,
                        input={"value": "direct"},
                    )
                ],
                user_context={"origin": "app"},
            )
        )

    @action("type == EventType.ToolResponseEvent && !has(attributes.chat_request_id)")
    @staticmethod
    def direct_response(event: Event, ctx: RunnerContext) -> None:
        """Receive only the responses to requests that no chat issued."""
        response = ToolResponseEvent.from_event(event)
        if len(response.responses) > 1:
            summary = ";".join(
                f"{r.call_id}/{r.tool_name}/{r.is_success()}/{r.get_text()}"
                for r in response.responses
            )
            ctx.send_event(OutputEvent(output=f"BATCH:{summary}"))
            return
        ctx.send_event(
            OutputEvent(
                output=(
                    f"DIRECT:{response.responses[0].get_text()}:"
                    f"{response.user_context}:{response.responses[0].is_success()}"
                )
            )
        )

    @action("type == EventType.ToolResponseEvent && has(attributes.chat_request_id)")
    @staticmethod
    def chat_response(event: Event, ctx: RunnerContext) -> None:
        """Receive the responses to the chat's own requests, naming its request."""
        response = ToolResponseEvent.from_event(event)
        expected = ctx.short_term_memory.get("chat_request_id")
        ctx.send_event(
            OutputEvent(output=f"CHATTOOL:{str(response.chat_request_id) == expected}")
        )

    @action(ChatResponseEvent.EVENT_TYPE)
    @staticmethod
    def chat_done(event: Event, ctx: RunnerContext) -> None:
        """Report the chat's final answer."""
        ctx.send_event(
            OutputEvent(
                output=f"CHAT:{ChatResponseEvent.from_event(event).response.text}"
            )
        )


def _run(mode: str, tmp_path: Path) -> list[str]:
    config = Configuration()
    config.set_string(
        "python.pythonpath",
        os.pathsep.join(
            (str(Path(__file__).parents[3]), sysconfig.get_paths()["purelib"])
        ),
    )
    config.set_string("restart-strategy.type", "disable")
    env = StreamExecutionEnvironment.get_execution_environment(config)
    env.set_parallelism(1)
    agents = AgentsExecutionEnvironment.get_execution_environment(env=env)
    agent = StandaloneToolAgent()
    if mode == "mixed":
        agent.add_resource(
            "model",
            ResourceType.CHAT_MODEL,
            ResourceDescriptor(
                clazz=f"{Model.__module__}.{Model.__name__}",
                model="fake",
                connection="unused",
                tools=["echo"],
            ),
        )
    output = (
        agents.from_datastream(
            input=env.from_collection([mode]), key_selector=InputKeySelector()
        )
        .apply(agent)
        .to_datastream()
    )
    result_dir = tmp_path / "results"
    output.map(str, Types.STRING()).add_sink(
        StreamingFileSink.for_row_format(
            str(result_dir), Encoder.simple_string_encoder()
        ).build()
    )
    agents.execute()
    return sorted(
        line
        for path in result_dir.rglob("*")
        if path.is_file()
        for line in path.read_text().splitlines()
    )


def test_direct_tool_call_without_a_registered_model(tmp_path: Path) -> None:
    assert _run("direct", tmp_path) == ["DIRECT:echo:direct:{'origin': 'app'}:True"]


def test_failed_standalone_tool_call_is_reported_not_raised(tmp_path: Path) -> None:
    """A direct call that fails is a failed response, and the job still finishes."""
    outputs = _run("failing", tmp_path)

    assert len(outputs) == 1
    assert outputs[0].startswith("DIRECT:")
    assert outputs[0].endswith(":{'origin': 'app'}:False")


def test_standalone_request_and_chat_in_one_job_both_finish(tmp_path: Path) -> None:
    """The chat sees only its own tool result: 3 messages, none from the direct call."""
    assert _run("mixed", tmp_path) == sorted(
        [
            "DIRECT:echo:direct:{'origin': 'app'}:True",
            "CHATTOOL:True",
            "CHAT:answer:3:echo:chat",
        ]
    )


def test_mixed_batch_is_answered_in_request_order_with_each_calls_own_failure(
    tmp_path: Path,
) -> None:
    """Order, identity and the generic failure text survive the operator and bridge."""
    assert _run("batch", tmp_path) == [
        "BATCH:b1/echo/True/echo:one;"
        "b2/missing/False/Tool `missing` does not exist.;"
        "b3/boom/False/Tool `boom` execute failed.;"
        "b4/echo/True/echo:four"
    ]
