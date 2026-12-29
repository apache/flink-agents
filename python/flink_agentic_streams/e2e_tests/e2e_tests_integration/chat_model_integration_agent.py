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
    tool,
)
from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.resource import (
    ResourceDescriptor,
    ResourceName,
)
from flink_agentic_streams.api.runner_context import RunnerContext


class ChatModelTestAgent(Agent):
    """Example agent demonstrating the new ChatModel architecture."""

    @chat_model_connection
    @staticmethod
    def openai_connection() -> ResourceDescriptor:
        """ChatModelConnection responsible for openai model service connection."""
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION,
            api_key=os.environ.get("OPENAI_API_KEY"),
        )

    @chat_model_connection
    @staticmethod
    def azure_openai_connection() -> ResourceDescriptor:
        """ChatModelConnection responsible for openai model service connection."""
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.AZURE_OPENAI_CONNECTION,
            api_key=os.environ.get("AZURE_OPENAI_API_KEY"),
            api_version=os.environ.get("AZURE_OPENAI_API_VERSION"),
            azure_endpoint=os.environ.get("AZURE_OPENAI_ENDPOINT"),
        )

    @chat_model_connection
    @staticmethod
    def dashscope_connection() -> ResourceDescriptor:
        """ChatModelConnection responsible for dashscope model service connection."""
        return ResourceDescriptor(clazz=ResourceName.ChatModel.DASHSCOPE_CONNECTION)

    @chat_model_connection
    @staticmethod
    def ollama_connection() -> ResourceDescriptor:
        """ChatModelConnection responsible for ollama model service connection."""
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_CONNECTION,
            host="http://localhost:11434",
            timeout=240.0,
        )

    @chat_model_setup
    @staticmethod
    def math_chat_model() -> ResourceDescriptor:
        """ChatModel which focus on math, and reuse ChatModelConnection."""
        model_provider = os.environ.get("MODEL_PROVIDER")
        if model_provider == "DashScope":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.DASHSCOPE_SETUP,
                connection="dashscope_connection",
                model=os.environ.get("DASHSCOPE_CHAT_MODEL", "qwen-plus"),
                tools=["add"],
            )
        elif model_provider == "Ollama":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.OLLAMA_SETUP,
                connection="ollama_connection",
                model=os.environ.get("OLLAMA_CHAT_MODEL", "qwen3:1.7b"),
                tools=["add"],
                extract_reasoning=True,
            )
        elif model_provider == "OpenAI":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP,
                connection="openai_connection",
                model=os.environ.get("OPENAI_CHAT_MODEL", "gpt-3.5-turbo"),
                tools=["add"],
            )
        elif model_provider == "AzureOpenAI":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.AZURE_OPENAI_SETUP,
                connection="azure_openai_connection",
                model=os.environ.get("AZURE_OPENAI_CHAT_MODEL", "gpt-5"),
                tools=["add"],
            )
        else:
            err_msg = f"Unknown model_provider {model_provider}"
            raise RuntimeError(err_msg)

    @chat_model_setup
    @staticmethod
    def creative_chat_model() -> ResourceDescriptor:
        """ChatModel which focus on text generate, and reuse ChatModelConnection."""
        model_provider = os.environ.get("MODEL_PROVIDER")
        if model_provider == "DashScope":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.DASHSCOPE_SETUP,
                connection="dashscope_connection",
                model=os.environ.get("DASHSCOPE_CHAT_MODEL", "qwen-plus"),
            )
        elif model_provider == "Ollama":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.OLLAMA_SETUP,
                connection="ollama_connection",
                model=os.environ.get("OLLAMA_CHAT_MODEL", "qwen3:1.7b"),
                extract_reasoning=True,
            )
        elif model_provider == "OpenAI":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP,
                connection="openai_connection",
                model=os.environ.get("OPENAI_CHAT_MODEL", "gpt-3.5-turbo"),
            )
        elif model_provider == "AzureOpenAI":
            return ResourceDescriptor(
                clazz=ResourceName.ChatModel.AZURE_OPENAI_SETUP,
                connection="azure_openai_connection",
                model=os.environ.get("AZURE_OPENAI_CHAT_MODEL", "gpt-5"),
            )
        else:
            err_msg = f"Unknown model_provider {model_provider}"
            raise RuntimeError(err_msg)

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
