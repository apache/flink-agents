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
from unittest.mock import MagicMock, patch

import httpx
import httpx2
import pytest
from openai import AzureOpenAI
from pydantic import ValidationError

from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.yaml.loader import build_agents
from flink_agentic_streams.integrations.chat_models.azure.azure_openai_chat_model import (
    AzureOpenAIChatModelConnection,
    AzureOpenAIChatModelSetup,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider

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


def test_custom_fields_reach_the_request_body_and_overrides_are_isolated() -> None:
    bodies: List[bytes] = []
    options = {"labels": ["one", "two"], "enabled": False}
    setup = AzureOpenAIChatModelSetup(
        connection="conn",
        model="deployment",
        additional_kwargs={"top_k": 20, "custom_options": options},
    )
    setup._resolved_connection = _connection(bodies)
    messages = [ChatMessage.user("hi")]

    setup.chat(messages, tools=[])
    setup.chat(messages, tools=[], top_k=8, custom_options={"limit": 2})
    setup.chat(messages, tools=[])

    first, changed, restored = [
        json.loads(body, object_pairs_hook=_reject_duplicates) for body in bodies
    ]
    assert first["top_k"] == 20
    assert first["custom_options"] == options
    assert "extra_body" not in first
    assert changed == {**first, "top_k": 8, "custom_options": {"limit": 2}}
    assert restored == first


def test_literal_extra_body_cannot_shadow_request_fields() -> None:
    nested = {"model": "other", "seed": 7, "messages": [], "tool_choice": "auto"}
    setup = AzureOpenAIChatModelSetup(
        connection="conn",
        model="deployment",
        additional_kwargs={"extra_body": nested, "seed": 9, "tool_choice": "auto"},
    )

    sent = _sent_body(setup)
    assert sent["extra_body"] == nested
    assert sent["model"] == "deployment"
    assert sent["seed"] == 9
    assert sent["messages"] == [{"role": "user", "content": "hi"}]
    assert "tool_choice" not in sent


def test_http_options_override_and_restore_connection_defaults() -> None:
    conn = AzureOpenAIChatModelConnection(
        api_key="test-key",
        azure_endpoint=_ENDPOINT,
        api_version=_API_VERSION,
        timeout=10,
        default_headers={"X-Route": "connection", "X-Default": "kept"},
        default_query={"region": "connection"},
    )
    setup = AzureOpenAIChatModelSetup(
        connection="conn",
        model="deployment",
        extra_headers={"X-Route": "setup"},
        extra_query={"region": "setup"},
        timeout=-1,
        additional_kwargs={"timeout": 2.5},
    )
    setup._resolved_connection = conn
    messages = [ChatMessage.user("hi")]
    with (
        conn.client,
        patch.object(
            httpx2.HTTPTransport,
            "handle_request",
            side_effect=lambda _: httpx2.Response(200, json=_COMPLETION),
        ) as send,
    ):
        setup.chat(
            messages,
            tools=[],
            extra_headers={"x-route": "call"},
            extra_query={"q": "a b"},
            timeout=0,
        )
        setup.chat(
            messages, tools=[], extra_headers=None, extra_query=None, timeout=None
        )
        setup.chat(messages, tools=[])

    requests = [call.args[0] for call in send.call_args_list]
    assert [r.headers.get_list("X-Route") for r in requests] == [
        ["call"],
        ["connection"],
        ["setup"],
    ]
    assert [r.url.params.get_list("region") for r in requests] == [
        ["connection"],
        ["connection"],
        ["setup"],
    ]
    assert [r.url.params.get("q") for r in requests] == ["a b", None, None]
    assert [r.extensions["timeout"]["read"] for r in requests] == [None, 10, 2.5]
    for request in requests:
        assert request.headers["X-Default"] == "kept"
        assert request.headers.get_list("api-key") == ["test-key"]
        assert request.url.params.get_list("api-version") == [_API_VERSION]
        assert set(json.loads(request.content)) == {"model", "messages"}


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
        ("extra_headers", {"X-Test": 1}),
        ("extra_headers", {"API-KEY": "different"}),
        ("extra_headers", {"X-Invalid Name": "value"}),
        ("extra_headers", {"X-Test": "bad\nvalue"}),
        ("extra_headers", {"X-Test": "secret\x01value"}),
        ("extra_headers", {"X-Test": "secret\xe9"}),
        ("extra_headers", {"X-Test": " secret"}),
        ("extra_query", {"API-VERSION": "old"}),
        ("extra_query", {1: "value"}),
        ("timeout", -1),
        ("timeout", float("inf")),
        ("timeout", True),
        ("timeout", 2_147_483.648),
    ],
)
def test_invalid_model_options_fail_before_http(key: str, value: Any) -> None:
    options = {"connection": "conn", "model": "deployment"}
    invalid = {key: value}
    bodies: List[bytes] = []
    setup = AzureOpenAIChatModelSetup(**options)
    setup._resolved_connection = _connection(bodies)
    with pytest.raises(ValueError, match=key) as error:
        setup.chat([ChatMessage.user("hi")], tools=[], **invalid)
    assert "secret" not in str(error.value)
    if key in {"extra_headers", "extra_query", "timeout"}:
        with pytest.raises(ValueError, match=key):
            setup._resolved_connection.chat(
                [ChatMessage.user("hi")], model="deployment", **invalid
            )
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
