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
"""Chat and embedding connections share the same request timeout contract."""

from typing import Any

import pytest
from pydantic import ValidationError

from flink_agents.api.chat_models.chat_model import BaseChatModelConnection
from flink_agents.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
)
from flink_agents.integrations.chat_models import (
    dashscope_chat_model,
    ollama_chat_model,
)
from flink_agents.integrations.embedding_models import (
    dashscope_embedding_model,
    openai_embedding_model,
)
from flink_agents.integrations.embedding_models.local import ollama_embedding_model


@pytest.mark.parametrize(
    ("connection", "kwargs", "default"),
    [
        (
            ollama_chat_model.OllamaChatModelConnection,
            {"host": "http://localhost:11434"},
            ollama_chat_model.DEFAULT_TIMEOUT,
        ),
        (
            dashscope_chat_model.DashScopeChatModelConnection,
            {"api_key": "fake-key"},
            dashscope_chat_model.DEFAULT_REQUEST_TIMEOUT,
        ),
        (
            ollama_embedding_model.OllamaEmbeddingModelConnection,
            {"host": "http://localhost:11434"},
            ollama_embedding_model.DEFAULT_TIMEOUT,
        ),
        (
            dashscope_embedding_model.DashScopeEmbeddingModelConnection,
            {"api_key": "fake-key"},
            dashscope_embedding_model.DEFAULT_REQUEST_TIMEOUT,
        ),
        (
            openai_embedding_model.OpenAIEmbeddingModelConnection,
            {"api_key": "fake-key"},
            openai_embedding_model.DEFAULT_REQUEST_TIMEOUT,
        ),
    ],
)
def test_request_timeout(
    connection: type[BaseChatModelConnection | BaseEmbeddingModelConnection],
    kwargs: dict[str, Any],
    default: float,
) -> None:
    key = (
        "timeout"
        if connection
        in (
            ollama_chat_model.OllamaChatModelConnection,
            ollama_embedding_model.OllamaEmbeddingModelConnection,
        )
        else "request_timeout"
    )
    assert getattr(connection(**kwargs), key) == default
    assert getattr(connection(**{key: 2.5}, **kwargs), key) == 2.5
    # None disables timeouts in HTTP clients, so only omission selects the default.
    with pytest.raises(ValidationError, match=key):
        connection(**{key: None}, **kwargs)
