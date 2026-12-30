# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements. See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership. The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License. You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied. See the License for the
# specific language governing permissions and limitations
# under the License.
"""Offline fixtures exercising chat defaults through real language bridges."""

from typing import Any, Sequence
from unittest.mock import MagicMock

from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelConnection
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.integrations.chat_models.openai.openai_chat_model import (
    OpenAIChatModelSetup,
)
from flink_agentic_streams.plan.resource.java.java_chat_model import JavaChatModelSetup
from flink_agentic_streams.runtime.java_resource_adapter import JavaResourceAdapterImpl


class ModelNameConnection(BaseChatModelConnection):
    """Return the request model so tests observe what reaches the connection."""

    def chat(self, messages: Sequence[ChatMessage], **kwargs: Any) -> ChatResult:
        model = kwargs["model"]
        texts = [message.text for message in messages]
        answer = model
        if "schema" in texts:
            assert len(kwargs["tools"]) == (1 if "skills" in texts else 0)
            answer = "|".join(texts)
        return ChatResult(message=ChatMessage.assistant(answer), model=model)


def create_setup(mode: str) -> OpenAIChatModelSetup:
    """Use real setup construction, default resolution, open, and chat delegation."""
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = ModelNameConnection()
    options = {} if mode == "omitted" else {"model": None}
    if mode == "explicit":
        options["model"] = "custom-model"
    setup = OpenAIChatModelSetup(
        connection="connection", resource_context=context, **options
    )
    setup.open()
    setup.prompt = Prompt.from_messages(
        [ChatMessage.system("{task}"), ChatMessage.user("example")]
    )
    setup.skill_discovery_prompt = "skills"
    setup.tools = [MagicMock(spec=Tool)]
    return setup


def check_java_setup(resource: Any, adapter: Any, expected: str) -> bool:
    """Exercise Python-to-Java calls and ensure overrides never mutate the setup."""
    for options in ({}, {"model": None}):
        wrapper = JavaChatModelSetup(
            resource,
            JavaResourceAdapterImpl(adapter),
            connection="connection",
            **options,
        )
        assert wrapper.model == expected
        messages = [ChatMessage.user("hello")]
        rendered = wrapper.render_prompt(messages, {"task": "review"})
        assert [msg.text for msg in rendered] == ["review", "example", "hello"]
        result = wrapper.chat(rendered, prompt_args=None, schema_instruction="schema")
        assert result.text == "review|schema|skills|example|hello"
        result = wrapper.chat(
            messages,
            prompt_args={"task": "review"},
            tools=[],
            schema_instruction="schema",
        )
        assert result.text == "review|schema|example|hello"
        # Exercise both normal setup calls and the explicit-empty-tools bridge.
        for call_options in ({}, {"tools": []}):
            result = wrapper.chat(messages, **call_options)
            assert result.text == expected
            assert result.model == expected
            result = wrapper.chat(messages, model="override-model", **call_options)
            assert result.text == "override-model"
            assert result.model == "override-model"
            assert wrapper.model == expected
            assert resource.getModel() == expected
            assert wrapper.chat(messages, **call_options).text == expected
    return True
