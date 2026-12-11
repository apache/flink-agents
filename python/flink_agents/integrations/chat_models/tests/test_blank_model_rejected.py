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
"""Chat model setups fail on a blank model instead of sending it.

Each setup is built with only a connection name and the model, so no service
is contacted. vLLM keeps its own message for a blank model and is tested in its
own module.
"""

from typing import Dict, Type
from unittest.mock import Mock

import pytest

from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_models.chat_model import BaseChatModelSetup
from flink_agents.integrations.chat_models import dashscope_chat_model
from flink_agents.integrations.chat_models.anthropic.anthropic_chat_model import (
    DEFAULT_ANTHROPIC_MODEL,
    AnthropicChatModelSetup,
)
from flink_agents.integrations.chat_models.azure.azure_openai_chat_model import (
    AzureOpenAIChatModelSetup,
)
from flink_agents.integrations.chat_models.ollama_chat_model import (
    OllamaChatModelSetup,
)
from flink_agents.integrations.chat_models.openai.openai_chat_model import (
    DEFAULT_OPENAI_MODEL,
    OpenAIChatModelSetup,
)
from flink_agents.integrations.chat_models.watsonx import watsonx_chat_model

SETUPS: Dict[str, Type[BaseChatModelSetup]] = {
    "OpenAI": OpenAIChatModelSetup,
    "Azure OpenAI": AzureOpenAIChatModelSetup,
    "Anthropic": AnthropicChatModelSetup,
    "Ollama": OllamaChatModelSetup,
    "IBM watsonx.ai": watsonx_chat_model.WatsonxChatModelSetup,
    "DashScope": dashscope_chat_model.DashScopeChatModelSetup,
}

DEFAULT_MODELS: Dict[str, str] = {
    "OpenAI": DEFAULT_OPENAI_MODEL,
    "Anthropic": DEFAULT_ANTHROPIC_MODEL,
    "IBM watsonx.ai": watsonx_chat_model.DEFAULT_MODEL,
    "DashScope": dashscope_chat_model.DEFAULT_MODEL,
}


@pytest.mark.parametrize("provider", list(SETUPS))
@pytest.mark.parametrize("model", ["", "   "])
def test_blank_model_rejected(provider: str, model: str) -> None:
    """A blank model raises when the setup is created."""
    with pytest.raises(ValueError, match="Chat model setup model must not be blank."):
        SETUPS[provider](connection="conn", model=model)


@pytest.mark.parametrize("provider", list(DEFAULT_MODELS))
def test_omitted_model_uses_the_default(provider: str) -> None:
    """An omitted model still resolves to the setup's default."""
    setup = SETUPS[provider](connection="conn")

    assert setup.model == DEFAULT_MODELS[provider]


@pytest.mark.parametrize("provider", list(DEFAULT_MODELS))
def test_null_model_uses_the_default(provider: str) -> None:
    """Explicit null resolves to the same default as omission."""
    setup = SETUPS[provider](connection="conn", model=None)
    assert setup.model == DEFAULT_MODELS[provider]
    assert setup.model_kwargs["model"] == DEFAULT_MODELS[provider]


@pytest.mark.parametrize("provider", list(DEFAULT_MODELS))
def test_resolved_default_and_override_reach_connection(provider: str) -> None:
    """Setup defaults and per-call models follow the actual chat delegation path."""
    setup = SETUPS[provider](connection="conn", model=None)
    connection = Mock()
    setup._resolved_connection = connection
    messages = [ChatMessage.user("hello")]

    setup.chat(messages, tools=[])
    assert connection.chat.call_args.kwargs["model"] == DEFAULT_MODELS[provider]
    setup.chat(messages, tools=[], model="override-model")
    assert connection.chat.call_args.kwargs["model"] == "override-model"
    assert setup.model == DEFAULT_MODELS[provider]
    assert setup.model_kwargs["model"] == DEFAULT_MODELS[provider]


@pytest.mark.parametrize(
    "connection_type",
    [
        dashscope_chat_model.DashScopeChatModelConnection,
        watsonx_chat_model.WatsonxChatModelConnection,
    ],
)
@pytest.mark.parametrize(
    "parameters", [{}, {"model": None}, {"model": ""}, {"model": "   "}, {"model": 42}]
)
def test_connection_requires_model_before_client_access(
    connection_type: type,
    parameters: dict,
) -> None:
    """An invalid request model is rejected before contacting the provider."""
    connection = connection_type.model_construct(api_key="test-key")
    with pytest.raises(ValueError, match="model.*non-blank string"):
        connection.chat([ChatMessage.user("hello")], **parameters)
