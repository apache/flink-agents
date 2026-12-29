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
"""Agent definitions exercising a deterministic mock chat model in Flink.

These agents run the built-in ``chat_model_action``/``tool_call_action`` flow and
in-action ``get_resource`` resolution against a mock chat model, so the resulting
content is stable without any external LLM service.
"""

import uuid
from typing import Any, Dict, List, Sequence

from pydantic import BaseModel
from pyflink.datastream import KeySelector

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    MessageRole,
    TextBlock,
    ToolCallBlock,
)
from flink_agentic_streams.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.decorators import (
    action,
    chat_model_connection,
    chat_model_setup,
    prompt,
    tool,
)
from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceType
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.tests.model_configurations import ChatSetupConfiguration


class MockChatModelInput(BaseModel):
    """Input record for the mock chat model agents.

    Attributes:
    ----------
    id : int
        Unique identifier used as the partition key.
    content : str
        The user message content fed to the agent.
    """

    id: int
    content: str


class MockChatModelOutput(BaseModel):
    """Output record capturing the deterministic chat model content.

    Attributes:
    ----------
    id : int
        Unique identifier echoed from the input record.
    result : str
        The chat model content produced for the record.
    """

    id: int
    result: str


class MockChatModelKeySelector(KeySelector):
    """KeySelector extracting the partition key from a MockChatModelInput."""

    def get_key(self, value: MockChatModelInput) -> int:
        """Extract key from MockChatModelInput."""
        return value.id


class MockChatModelConnection(BaseChatModelConnection):
    """Mock chat model connection integrating prompt and tool."""

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Generate a tool call or a response according to input.

        A non-``None`` ``output_schema`` is rejected: this connection has no native
        structured-output translation. Declaring the parameter keeps a caller-supplied
        schema out of ``**kwargs``.
        """
        self._reject_unsupported_output_schema(output_schema)
        if "sum" in messages[-1].text:
            input = messages[-1].text
            # Validate the tool was bound before the model was invoked.
            assert tools[0].name == "add"

            tool_call = ToolCallBlock(
                call_id=str(uuid.uuid4()), name="add", input={"a": 1, "b": 2}
            )
            return ChatResult(
                message=ChatMessage.assistant(
                    [
                        TextBlock(text=input),
                        tool_call,
                    ]
                )
            )
        content = "\n".join(
            [
                (
                    "".join(
                        b.text
                        for b in message.blocks[0].blocks
                        if isinstance(b, TextBlock)
                    )
                    if message.role == MessageRole.TOOL
                    else message.text
                )
                for message in messages
            ]
        )
        return ChatResult(message=ChatMessage.assistant(content))


class RowOutputConnection(BaseChatModelConnection):
    """Return a decimal and an instant that would lose precision in a float or datetime."""

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Return a fixed JSON response for the prompt-based Row schema."""
        self._reject_unsupported_output_schema(output_schema)
        return ChatResult(
            message=ChatMessage.assistant(
                '{"price":12345678901234567890.123400,"time":"1969-12-31T23:59:59.123456789Z"}'
            )
        )


class MockChatModel(BaseChatModelSetup):
    """Mock chat model setup integrating prompt and tool."""

    _setup_configuration = ChatSetupConfiguration

    def open(self) -> None:
        """Resolve the mock connection, prompt, and tools."""
        super().open()

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return model kwargs."""
        return {}

    def chat(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Execute chat conversation."""
        server = self.resource_context.get_resource(
            self.connection, ResourceType.CHAT_MODEL_CONNECTION
        )

        if self.prompt is not None:
            if isinstance(self.prompt, str):
                prompt = self.resource_context.get_resource(
                    self.prompt, ResourceType.PROMPT
                )
            else:
                prompt = self.prompt

            if "sum" in messages[-1].text:
                str_prompt_args = (
                    {k: str(v) for k, v in prompt_args.items()} if prompt_args else {}
                )
                messages = prompt.format_messages(variables=str_prompt_args)

        return server.chat(messages, tools=self._get_tools(), **kwargs)


class BuiltInActionAgent(Agent):
    """Agent driving the built-in chat/tool actions with a mock chat model."""

    @prompt
    @staticmethod
    def prompt() -> Prompt:
        """Prompt used by the mock chat model."""
        return Prompt.from_text(
            text="Please call the appropriate tool to do the following task: {task}",
        )

    @chat_model_connection
    @staticmethod
    def mock_connection() -> ResourceDescriptor:
        """Chat model connection used by the mock chat model."""
        return ResourceDescriptor(
            clazz=f"{MockChatModelConnection.__module__}."
            f"{MockChatModelConnection.__name__}"
        )

    @chat_model_setup
    @staticmethod
    def mock_chat_model() -> ResourceDescriptor:
        """Chat model referenced by the ChatRequestEvent."""
        return ResourceDescriptor(
            clazz=f"{MockChatModel.__module__}.{MockChatModel.__name__}",
            connection="mock_connection",
            model="mock-model",
            prompt="prompt",
            tools=["add"],
        )

    @tool
    @staticmethod
    def add(a: int, b: int) -> int:
        """Calculate the sum of a and b.

        Parameters
        ----------
        a : int
            The first operand
        b : int
            The second operand

        Returns:
        -------
        int:
            The sum of a and b
        """
        return a + b

    @action(EventType.InputEvent)
    @staticmethod
    def process_input(event: Event, ctx: RunnerContext) -> None:
        """Send a ChatRequestEvent to trigger the built-in actions."""
        input_data = MockChatModelInput.model_validate(
            InputEvent.from_event(event).input
        )
        # Carry the record id across the chat round-trip via per-key memory,
        # since ChatResponseEvent does not echo the original input.
        ctx.short_term_memory.set("input_id", input_data.id)
        ctx.send_event(
            ChatRequestEvent(
                model="mock_chat_model",
                messages=[ChatMessage.of(MessageRole.USER, input_data.content)],
                prompt_args={"task": input_data.content},
            )
        )

    @action(EventType.ChatResponseEvent)
    @staticmethod
    def process_chat_response(event: Event, ctx: RunnerContext) -> None:
        """Emit the chat model content, keyed by the original record id."""
        response = ChatResponseEvent.from_event(event).response
        input_id = ctx.short_term_memory.get("input_id")
        ctx.send_event(
            OutputEvent(output=MockChatModelOutput(id=input_id, result=response.text))
        )


class MockChatConfiguration(ChatSetupConfiguration):
    HOST = ResourceOption("host", str, required=True)
    DESC = ResourceOption("desc", str, required=True)


class GetResourceChatModel(BaseChatModelSetup):
    """Mock chat model setup carrying custom descriptor fields."""

    _setup_configuration = MockChatConfiguration

    host: str
    desc: str

    def open(self) -> None:
        """Do nothing."""

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return model kwargs."""
        return {}

    def chat(self, messages: Sequence[ChatMessage], **kwargs: Any) -> ChatResult:
        """Echo the input alongside the custom descriptor fields."""
        return ChatResult(
            message=ChatMessage.assistant(f"{messages[0].text} {self.host} {self.desc}")
        )


class GetResourceAgent(Agent):
    """Agent resolving a chat model via get_resource inside an action."""

    @chat_model_setup
    @staticmethod
    def mock_chat_model() -> ResourceDescriptor:
        """Chat model carrying custom descriptor fields."""
        return ResourceDescriptor(
            clazz=f"{GetResourceChatModel.__module__}.{GetResourceChatModel.__name__}",
            host="8.8.8.8",
            desc="mock chat model just for testing.",
            connection="mock",
            model="mock-model",
        )

    @action(EventType.InputEvent)
    @staticmethod
    def mock_action(event: Event, ctx: RunnerContext) -> None:
        """Resolve the chat model and emit its content, keyed by record id."""
        input_data = MockChatModelInput.model_validate(
            InputEvent.from_event(event).input
        )
        mock_chat_model = ctx.get_resource(
            name="mock_chat_model", type=ResourceType.CHAT_MODEL
        )
        content = mock_chat_model.chat(
            messages=[ChatMessage.of(MessageRole.USER, input_data.content)]
        ).text
        ctx.send_event(
            OutputEvent(output=MockChatModelOutput(id=input_data.id, result=content))
        )
