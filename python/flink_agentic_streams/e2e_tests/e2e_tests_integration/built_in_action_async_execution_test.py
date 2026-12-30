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
from threading import Barrier
from typing import Any, Dict, Sequence

from pyflink.common import Configuration
from pyflink.datastream import StreamExecutionEnvironment
from typing_extensions import override

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    MessageRole,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelSetup
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.core_options import AgentExecutionOptions
from flink_agentic_streams.api.decorators import action, chat_model_setup, tool
from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.execution_environment import AgentsExecutionEnvironment
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.tests.model_configurations import ChatSetupConfiguration

# The two keys run on one subtask. A serial implementation cannot pass either
# rendezvous. Bound the waits so a regression fails instead of hanging.
_chat_calls = Barrier(2, timeout=10)
_tool_calls = Barrier(2, timeout=10)


class SlowMockChatModel(BaseChatModelSetup):
    """Mock ChatModel with slow connection."""

    _setup_configuration = ChatSetupConfiguration

    def open(self) -> None:
        """Resolve tools without opening an external connection."""
        self.tools = [
            self.resource_context.get_resource(name, ResourceType.TOOL)
            for name in self.tools
        ]

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return {}

    @override
    def chat(self, messages: Sequence[ChatMessage], **kwargs: Any) -> ChatResult:
        if messages[-1].role == MessageRole.TOOL:
            result = messages[-1].blocks[0]
            assert isinstance(result, ToolResultBlock)
            text = result.blocks[0]
            assert isinstance(text, TextBlock)
            return ChatResult(message=ChatMessage.assistant(text.text))

        _chat_calls.wait()
        value = int(messages[-1].text)
        call = ToolCallBlock(call_id=str(value), name="add", input={"a": value, "b": 2})
        return ChatResult(message=ChatMessage.assistant([call]))


class AsyncTestAgent(Agent):
    """Agent for testing async execution."""

    @chat_model_setup
    @staticmethod
    def slow_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=f"{SlowMockChatModel.__module__}.{SlowMockChatModel.__name__}",
            connection="placement",
            model="slow-mock-model",
            tools=["add"],
        )

    @tool
    @staticmethod
    def add(a: int, b: int) -> int:
        """Calculate the sum of a and b."""
        _tool_calls.wait()
        return a + b

    @action(EventType.InputEvent)
    @staticmethod
    def process_input(event: Event, ctx: RunnerContext) -> None:
        input_event = InputEvent.from_event(event)
        input = input_event.input
        ctx.send_event(
            ChatRequestEvent(
                model="slow_chat_model",
                messages=[ChatMessage.of(MessageRole.USER, input)],
                prompt_args={"task": input},
            )
        )

    @action(EventType.ChatResponseEvent)
    @staticmethod
    def process_chat_response(event: Event, ctx: RunnerContext) -> None:
        input = ChatResponseEvent.from_event(event).response
        ctx.send_event(OutputEvent(output=input.text))


def test_built_in_actions_async_execution() -> None:
    """Both chat and tool execution must overlap across keys and return results."""
    config = Configuration()
    config.set_string("restart-strategy.type", "disable")
    env = StreamExecutionEnvironment.get_execution_environment(config)
    env.set_parallelism(1)
    agents = AgentsExecutionEnvironment.get_execution_environment(env=env)
    agents.get_config().set(AgentExecutionOptions.NUM_ASYNC_THREADS, 2)
    agents.get_config().set(AgentExecutionOptions.MAX_IN_FLIGHT_INPUT_RECORDS, 2)
    agents.get_config().set(AgentExecutionOptions.MODEL_MAX_RETRIES, 0)
    output = (
        agents.from_datastream(
            input=env.from_collection(["1", "2"]), key_selector=lambda value: value
        )
        .apply(AsyncTestAgent())
        .to_datastream()
    )
    with output.execute_and_collect() as results:
        assert sorted(results) == ["3", "4"]
