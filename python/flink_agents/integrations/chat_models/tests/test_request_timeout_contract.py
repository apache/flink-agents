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
"""Chat model connections take a numeric timeout or none at all.

An omitted timeout uses the connection's default. ``None`` is
rejected instead of being mapped to the default, because ``None`` means "no
timeout" to HTTP clients such as HTTPX. Building a connection contacts no
service.
"""

from typing import Any, Dict, Tuple, Type
from unittest.mock import patch

import pytest
from pydantic import ValidationError

from flink_agents.api.chat_models.chat_model import BaseChatModelConnection
from flink_agents.integrations.chat_models import (
    dashscope_chat_model,
    ollama_chat_model,
)

CONNECTIONS: Dict[str, Tuple[Type[BaseChatModelConnection], Dict[str, Any], float]] = {
    "Ollama": (
        ollama_chat_model.OllamaChatModelConnection,
        {"host": "http://localhost:11434"},
        ollama_chat_model.DEFAULT_TIMEOUT,
    ),
    "DashScope": (
        dashscope_chat_model.DashScopeChatModelConnection,
        {"api_key": "fake-key"},
        dashscope_chat_model.DEFAULT_REQUEST_TIMEOUT,
    ),
}


@pytest.mark.parametrize("provider", list(CONNECTIONS))
def test_omitted_request_timeout_uses_the_default(provider: str) -> None:
    """Omitting request_timeout keeps the connection's default."""
    cls, kwargs, default = CONNECTIONS[provider]

    key = "timeout" if provider == "Ollama" else "request_timeout"
    assert getattr(cls(**kwargs), key) == default


@pytest.mark.parametrize("provider", list(CONNECTIONS))
def test_numeric_request_timeout_is_used(provider: str) -> None:
    """A numeric request_timeout is used as given."""
    cls, kwargs, _ = CONNECTIONS[provider]

    key = "timeout" if provider == "Ollama" else "request_timeout"
    assert getattr(cls(**{key: 2.5}, **kwargs), key) == 2.5


@pytest.mark.parametrize("provider", list(CONNECTIONS))
def test_none_request_timeout_rejected(provider: str) -> None:
    """None is a validation error, not a second way to select the default."""
    cls, kwargs, _ = CONNECTIONS[provider]

    key = "timeout" if provider == "Ollama" else "request_timeout"
    with pytest.raises(ValidationError, match=key):
        cls(**{key: None}, **kwargs)


def test_ollama_requires_nonempty_host() -> None:
    with pytest.raises(TypeError, match="host"):
        ollama_chat_model.OllamaChatModelConnection()
    for host in (None, ""):
        with pytest.raises(ValidationError, match="host"):
            ollama_chat_model.OllamaChatModelConnection(host=host)


def test_ollama_rejects_unknown_timeout_key() -> None:
    with pytest.raises(ValidationError, match="request_timeout"):
        ollama_chat_model.OllamaChatModelConnection(
            host="http://localhost:11434", request_timeout=5
        )


@pytest.mark.parametrize("value", [False, True, 0, -1, float("inf"), float("nan")])
def test_ollama_rejects_invalid_timeout(value: bool | int | float) -> None:
    with pytest.raises(ValidationError, match="timeout"):
        ollama_chat_model.OllamaChatModelConnection(
            host="http://localhost:11434", timeout=value
        )


@pytest.mark.parametrize(
    ("arguments", "host", "timeout"),
    [
        ({"host": "http://localhost:11434"}, "http://localhost:11434", 60.0),
        (
            {"host": "http://ollama:11434", "timeout": 0.5},
            "http://ollama:11434",
            0.5,
        ),
    ],
)
def test_ollama_arguments_reach_sdk(
    arguments: dict[str, Any], host: str, timeout: float
) -> None:
    with patch.object(ollama_chat_model, "Client") as sdk:
        connection = ollama_chat_model.OllamaChatModelConnection(**arguments)
        assert connection.client is sdk.return_value
        sdk.assert_called_once_with(host=host, timeout=timeout)
