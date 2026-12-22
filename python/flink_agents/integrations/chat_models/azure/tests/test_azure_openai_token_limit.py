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
"""Azure OpenAI setup options, checked on the HTTP body the client sends."""

import json
from pathlib import Path
from typing import Any, Dict, List, Tuple
from unittest.mock import MagicMock

import httpx
import pytest
from openai import AzureOpenAI
from pydantic import ValidationError

from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.resource import ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.yaml.loader import build_agents
from flink_agents.integrations.chat_models.azure.azure_openai_chat_model import (
    AzureOpenAIChatModelConnection,
    AzureOpenAIChatModelSetup,
)
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.resource_provider import PythonResourceProvider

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
    setup._resolved_connection = _connection(bodies)
    setup.chat([ChatMessage.user("hi")], tools=[])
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


def test_flat_overrides_apply_to_one_request() -> None:
    """Overrides replace whole values, and the next request uses the setup again."""
    bodies: List[bytes] = []
    setup = AzureOpenAIChatModelSetup(
        connection="conn",
        model="deployment",
        model_of_azure_deployment="gpt-4o-mini",
        temperature=0.5,
        max_completion_tokens="2147483647",
        additional_kwargs={
            "seed": 7,
            "user": "base",
            "metadata": {"setup": "yes"},
        },
    )
    setup._resolved_connection = _connection(bodies)
    messages = [ChatMessage.user("hi")]
    before = setup.chat(messages, tools=[])
    changed = setup.chat(
        messages,
        tools=[],
        model="other-deployment",
        model_of_azure_deployment="gpt-4.1",
        temperature="2",
        max_completion_tokens="1",
        logprobs=True,
        top_logprobs=3,
        seed=9,
        metadata={"override": "yes"},
    )
    cleared = setup.chat(
        messages,
        tools=[],
        temperature=None,
        max_completion_tokens=None,
        model_of_azure_deployment=None,
    )
    after = setup.chat(messages, tools=[])

    base, override, empty, restored = [
        json.loads(body, object_pairs_hook=_reject_duplicates) for body in bodies
    ]
    assert base == {
        "model": "deployment",
        "messages": [{"role": "user", "content": "hi"}],
        "temperature": 0.5,
        "max_completion_tokens": 2_147_483_647,
        "seed": 7,
        "user": "base",
        "metadata": {"setup": "yes"},
    }
    assert restored == base
    assert override == {
        **base,
        "model": "other-deployment",
        "temperature": 2.0,
        "max_completion_tokens": 1,
        "logprobs": True,
        "top_logprobs": 3,
        "seed": 9,
        "metadata": {"override": "yes"},
    }
    assert empty == {**base, "temperature": None, "max_completion_tokens": None}
    assert before.model == after.model == "gpt-4o-mini"
    assert changed.model == "gpt-4.1"
    assert cleared.model is None


def test_logprobs_can_be_disabled_for_one_request() -> None:
    bodies: List[bytes] = []
    setup = AzureOpenAIChatModelSetup(
        connection="conn", model="deployment", additional_kwargs={"logprobs": True}
    )
    setup._resolved_connection = _connection(bodies)
    messages = [ChatMessage.user("hi")]

    setup.chat(messages, tools=[], logprobs=False)
    setup.chat(messages, tools=[])

    disabled, restored = [json.loads(body) for body in bodies]
    assert disabled["logprobs"] is False
    assert restored["logprobs"] is True


def test_sdk_extra_body_respects_request_and_model_fields() -> None:
    bodies: List[bytes] = []
    setup = AzureOpenAIChatModelSetup(connection="conn", model="deployment")
    setup._resolved_connection = _connection(bodies)
    messages = [ChatMessage.user("hi")]
    for key in (
        "messages",
        "tools",
        "tool_choice",
        "parallel_tool_calls",
        "output_schema",
        "additional_kwargs",
        "model",
        "model_of_azure_deployment",
        "max_completion_tokens",
    ):
        with pytest.raises(ValueError, match=f"extra_body.*{key}"):
            setup.chat(messages, tools=[], extra_body={key: "replacement"})
    for invalid in ([], {1: "invalid"}):
        with pytest.raises(ValueError, match="extra_body.*string keys"):
            setup.chat(messages, tools=[], extra_body=invalid)
    assert not bodies

    body = {"custom_option": 7, "response_format": {"type": "json_object"}}
    setup.chat(messages, tools=[], extra_body=body)
    (request,) = bodies
    sent = json.loads(request, object_pairs_hook=_reject_duplicates)
    assert sent["custom_option"] == 7
    assert sent["response_format"] == body["response_format"]


@pytest.mark.parametrize(
    ("key", "initial", "override"), [("seed", 7, 9), ("logprobs", True, False)]
)
def test_sdk_extra_body_cannot_shadow_a_flat_override(
    key: str, initial: Any, override: Any
) -> None:
    bodies: List[bytes] = []
    setup = AzureOpenAIChatModelSetup(
        connection="conn",
        model="deployment",
        additional_kwargs={"extra_body": {key: initial}},
    )
    setup._resolved_connection = _connection(bodies)
    messages = [ChatMessage.user("hi")]

    with pytest.raises(ValueError, match=f"extra_body.*{key}"):
        setup.chat(messages, tools=[], **{key: override})
    assert not bodies
    setup.chat(messages, tools=[])
    assert json.loads(bodies[0])[key] == initial


@pytest.mark.parametrize(
    ("key", "value"), [("max_tokens", 256), ("logprobs", True), ("top_logprobs", 3)]
)
def test_provider_extras_rejected_as_named_options(key: str, value: Any) -> None:
    with pytest.raises(ValidationError, match=key):
        AzureOpenAIChatModelSetup(
            connection="conn", model="my-deployment", **{key: value}
        )


@pytest.mark.parametrize("limit", [0, -5])
def test_non_positive_max_completion_tokens_rejected(limit: int) -> None:
    with pytest.raises(ValidationError, match="below minimum 1") as error:
        AzureOpenAIChatModelSetup(
            connection="conn", model="my-deployment", max_completion_tokens=limit
        )
    assert "max_completion_tokens" in str(error.value)
    assert "input_value" not in str(error.value)


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("max_completion_tokens", 0),
        ("max_completion_tokens", -1),
        ("max_completion_tokens", 2_147_483_648),
        ("max_completion_tokens", 4_294_967_297),
        ("max_completion_tokens", True),
        ("max_completion_tokens", 1.5),
        ("temperature", -0.1),
        ("temperature", 2.1),
        ("temperature", float("nan")),
        ("model", None),
        ("model", "  "),
        ("model_of_azure_deployment", "  "),
        ("additional_kwargs", None),
    ],
)
def test_invalid_model_options_fail_before_http(key: str, value: Any) -> None:
    options = {"connection": "conn", "model": "deployment"}
    invalid = {key: value}
    bodies: List[bytes] = []
    setup = AzureOpenAIChatModelSetup(**options)
    setup._resolved_connection = _connection(bodies)
    with pytest.raises(ValueError, match=key):
        setup.chat([ChatMessage.user("hi")], tools=[], **invalid)
    assert not bodies

    with pytest.raises(ValueError, match=key):
        AzureOpenAIChatModelSetup(**{**options, **invalid})
    with pytest.raises(ValueError, match=key):
        AzureOpenAIChatModelSetup(**options, additional_kwargs=invalid)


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
        "        max_completion_tokens: -1\n"
        "        additional_kwargs:\n"
        "          max_completion_tokens: '256'\n"
    )

    agents, _, _ = build_agents(path)
    descriptor = agents["a"].resources[ResourceType.CHAT_MODEL]["azure"]
    bodies: List[bytes] = []
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = _connection(bodies)
    setup = PythonResourceProvider.get("azure", descriptor).provide(
        context, AgentConfiguration()
    )
    setup.open()
    setup.chat([ChatMessage.user("hi")], tools=[])

    context.get_resource.assert_called_once_with(
        "azure_conn", ResourceType.CHAT_MODEL_CONNECTION
    )
    (request,) = bodies
    body = json.loads(request, object_pairs_hook=_reject_duplicates)

    assert body["max_completion_tokens"] == 256
    assert "max_tokens" not in body
