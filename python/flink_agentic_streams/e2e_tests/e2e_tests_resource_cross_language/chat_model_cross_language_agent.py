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
import os

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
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
from flink_agentic_streams.api.resource import (
    JavaResourceDescriptor,
    ResourceDescriptor,
    ResourceName,
)
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.e2e_tests.e2e_tests_resource_cross_language import (
    DEFAULT_OLLAMA_CHAT_MODEL,
)


class ChatModelCrossLanguageAgent(Agent):
    """Example agent demonstrating cross-language integration testing.

    This test includes:
    - Python scheduling Java ChatModel
    - Java ChatModel scheduling Python Prompt
    - Java ChatModel scheduling Python Tool
    """

    @prompt
    @staticmethod
    def from_text_prompt() -> Prompt:
        """Prompt for instruction."""
        return Prompt.from_text("Please answer the user's question.")

    @prompt
    @staticmethod
    def from_messages_prompt() -> Prompt:
        """Prompt for instruction."""
        return Prompt.from_messages(
            messages=[
                ChatMessage.of(
                    MessageRole.SYSTEM,
                    "Please answer the user's question.",
                ),
            ],
        )

    @chat_model_connection
    @staticmethod
    def ollama_connection_python() -> ResourceDescriptor:
        """ChatModelConnection responsible for ollama model service connection."""
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_CONNECTION,
            host="http://localhost:11434",
            timeout=240.0,
        )

    @chat_model_connection
    @staticmethod
    def ollama_connection_java() -> ResourceDescriptor:
        """ChatModelConnection responsible for ollama model service connection."""
        return JavaResourceDescriptor(
            clazz=ResourceName.ChatModel.Java.OLLAMA_CONNECTION,
            host="http://localhost:11434",
            timeout=120,
        )

    @chat_model_setup
    @staticmethod
    def math_chat_model() -> ResourceDescriptor:
        """ChatModel which focus on math, and reuse ChatModelConnection."""
        return JavaResourceDescriptor(
            clazz=ResourceName.ChatModel.Java.OLLAMA_SETUP,
            connection="ollama_connection_python",
            model=os.environ.get("OLLAMA_CHAT_MODEL", DEFAULT_OLLAMA_CHAT_MODEL),
            prompt="from_messages_prompt",
            tools=["add"],
            think=False,
        )

    @chat_model_setup
    @staticmethod
    def creative_chat_model() -> ResourceDescriptor:
        """ChatModel which focus on text generate, and reuse ChatModelConnection."""
        return JavaResourceDescriptor(
            clazz=ResourceName.ChatModel.Java.OLLAMA_SETUP,
            connection="ollama_connection_java",
            model=os.environ.get("OLLAMA_CHAT_MODEL", DEFAULT_OLLAMA_CHAT_MODEL),
            prompt="from_text_prompt",
            think=False,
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
        """User defined action for processing input.

        In this action, we will send ChatRequestEvent to trigger built-in actions.
        """
        input_event = InputEvent.from_event(event)
        input_text = input_event.input.lower()
        model_name = (
            "math_chat_model"
            if ("calculate" in input_text or "sum" in input_text)
            else "creative_chat_model"
        )
        ctx.send_event(
            ChatRequestEvent(
                model=model_name,
                messages=[ChatMessage.of(MessageRole.USER, input_event.input)],
            )
        )

    @action(EventType.ChatResponseEvent)
    @staticmethod
    def process_chat_response(event: Event, ctx: RunnerContext) -> None:
        """User defined action for processing chat model response."""
        chat_response = ChatResponseEvent.from_event(event)
        input = chat_response.response
        if chat_response.response and input.text:
            ctx.send_event(OutputEvent(output=input.text))
