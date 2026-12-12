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
"""Ollama chat connection validation and SDK arguments."""

from typing import Any
from unittest.mock import patch

import pytest
from pydantic import ValidationError

from flink_agents.integrations.chat_models import ollama_chat_model


def test_ollama_requires_nonempty_host() -> None:
    with pytest.raises(TypeError, match="host"):
        ollama_chat_model.OllamaChatModelConnection()
    for host in (None, ""):
        with pytest.raises(ValidationError, match="host"):
            ollama_chat_model.OllamaChatModelConnection(host=host)


def test_ollama_rejects_unknown_timeout_key() -> None:
    with pytest.raises(ValidationError, match="requestTimeout"):
        ollama_chat_model.OllamaChatModelConnection(
            host="http://localhost:11434", requestTimeout=5
        )


@pytest.mark.parametrize("value", [False, True, 0, -1, float("inf"), float("nan")])
def test_ollama_rejects_invalid_timeout(value: bool | int | float) -> None:
    with pytest.raises(ValidationError, match="request_timeout"):
        ollama_chat_model.OllamaChatModelConnection(
            host="http://localhost:11434", request_timeout=value
        )


@pytest.mark.parametrize(
    ("arguments", "host", "timeout"),
    [
        ({"host": "http://localhost:11434"}, "http://localhost:11434", 60.0),
        (
            {"host": "http://ollama:11434", "request_timeout": 0.5},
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
