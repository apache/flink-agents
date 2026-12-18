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
"""The Azure OpenAI token limit, checked on the HTTP body the client sends."""

import json
from pathlib import Path
from typing import Any, Dict, List, Tuple

import httpx
import pytest
from openai import AzureOpenAI
from pydantic import ValidationError

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.resource import ResourceType
from flink_agents.api.yaml.loader import build_agents
from flink_agents.integrations.chat_models.azure.azure_openai_chat_model import (
    AzureOpenAIChatModelConnection,
    AzureOpenAIChatModelSetup,
)

_ENDPOINT = "https://example.openai.azure.com"
_API_VERSION = "2024-10-21"
_COMPLETION = {
    "id": "chatcmpl-test",
    "object": "chat.completion",
    "created": 0,
    "model": "gpt-4o",
    "choices": [
        {
            "index": 0,
            "finish_reason": "stop",
            "message": {"role": "assistant", "content": "ok"},
        }
    ],
}


def _reject_duplicates(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
    keys = [key for key, _ in pairs]
    duplicates = {key for key in keys if keys.count(key) > 1}
    if duplicates:
        msg = f"request body repeats {sorted(duplicates)}"
        raise AssertionError(msg)
    return dict(pairs)


def _connection(bodies: List[bytes]) -> AzureOpenAIChatModelConnection:
    """A connection whose client records each request body and answers it."""

    def handler(request: httpx.Request) -> httpx.Response:
        bodies.append(request.content)
        return httpx.Response(200, json=_COMPLETION)

    connection = AzureOpenAIChatModelConnection(
        api_key="test-key", azure_endpoint=_ENDPOINT, api_version=_API_VERSION
    )
    connection._client = AzureOpenAI(
        api_key="test-key",
        azure_endpoint=_ENDPOINT,
        api_version=_API_VERSION,
        http_client=httpx.Client(transport=httpx.MockTransport(handler)),
    )
    return connection


def _sent_body(setup: AzureOpenAIChatModelSetup) -> Dict[str, Any]:
    """Send one chat with the setup's parameters and return the JSON body sent."""
    bodies: List[bytes] = []
    _connection(bodies).chat(
        messages=[ChatMessage.of(MessageRole.USER, "hi")], **setup.model_kwargs
    )
    (body,) = bodies
    return json.loads(body, object_pairs_hook=_reject_duplicates)


def test_max_completion_tokens_reaches_request_body() -> None:
    setup = AzureOpenAIChatModelSetup(
        connection="conn", model="my-deployment", max_completion_tokens=256
    )

    body = _sent_body(setup)

    assert body["max_completion_tokens"] == 256
    assert "max_tokens" not in body


def test_unset_token_limit_sends_neither_field() -> None:
    body = _sent_body(
        AzureOpenAIChatModelSetup(connection="conn", model="my-deployment")
    )

    assert "max_completion_tokens" not in body
    assert "max_tokens" not in body


def test_max_tokens_in_additional_kwargs_is_sent_as_is() -> None:
    """For deployments that only accept the older field."""
    setup = AzureOpenAIChatModelSetup(
        connection="conn",
        model="my-deployment",
        additional_kwargs={"max_tokens": 256},
    )

    body = _sent_body(setup)

    assert body["max_tokens"] == 256
    assert "max_completion_tokens" not in body


def test_max_completion_tokens_in_additional_kwargs_rejected() -> None:
    with pytest.raises(ValueError, match="max_completion_tokens"):
        _connection([]).chat(
            messages=[ChatMessage.of(MessageRole.USER, "hi")],
            model="my-deployment",
            additional_kwargs={"max_completion_tokens": 256},
        )


def test_max_tokens_rejected_at_construction() -> None:
    with pytest.raises(ValidationError, match="max_tokens"):
        AzureOpenAIChatModelSetup(
            connection="conn", model="my-deployment", max_tokens=256
        )


@pytest.mark.parametrize("limit", [0, -5])
def test_non_positive_max_completion_tokens_rejected(limit: int) -> None:
    with pytest.raises(ValidationError, match="greater than 0") as error:
        AzureOpenAIChatModelSetup(
            connection="conn", model="my-deployment", max_completion_tokens=limit
        )
    assert "max_completion_tokens" in str(error.value)


def test_yaml_max_completion_tokens_reaches_request_body(tmp_path: Path) -> None:
    path = tmp_path / "azure.yaml"
    path.write_text(
        "agents:\n"
        "  - name: a\n"
        "    chat_model_setups:\n"
        "      - name: azure\n"
        "        clazz: azure_openai\n"
        "        connection: azure_conn\n"
        "        model: my-deployment\n"
        "        max_completion_tokens: 256\n"
    )

    agents, _, _ = build_agents(path)
    descriptor = agents["a"].resources[ResourceType.CHAT_MODEL]["azure"]
    body = _sent_body(AzureOpenAIChatModelSetup(**descriptor.arguments))

    assert body["max_completion_tokens"] == 256
    assert "max_tokens" not in body
