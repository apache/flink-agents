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
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from threading import Thread
from unittest.mock import MagicMock

import pytest

from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.resource import ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.yaml.loader import build_agents
from flink_agents.integrations.chat_models.anthropic.anthropic_chat_model import (
    AnthropicChatModelConnection,
    AnthropicChatModelSetup,
)


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("api_key", None),
        ("api_key", "  "),
        ("api_key", 42),
        ("max_retries", None),
        ("max_retries", -1),
        ("max_retries", 1.5),
        ("max_retries", True),
        ("max_retries", 2**31),
        ("timeout", -1),
        ("timeout", float("inf")),
        ("timeout", True),
        ("model", "misplaced"),
    ],
)
def test_connection_rejects_invalid_options(key, value):
    with pytest.raises(ValueError, match=key):
        AnthropicChatModelConnection(**{"api_key": "test-key", key: value})


@pytest.mark.parametrize(("options", "expected"), [({}, 3), ({"max_retries": 2}, 2)])
def test_sdk_retry_limit_and_default_timeout(options, expected):
    connection = AnthropicChatModelConnection("test-key", **options)
    with connection.client as client:
        assert client.max_retries == expected
        assert client.timeout == 60.0


@pytest.mark.parametrize("options", [{}, {"model": None}])
def test_setup_defaults_survive_round_trip(options):
    setup = AnthropicChatModelSetup("server", **options)
    restored = AnthropicChatModelSetup.model_validate(setup.model_dump())
    assert restored.model_kwargs == {
        "model": "claude-sonnet-4-6",
        "max_tokens": 1024,
        "temperature": 0.1,
        "json_prefill": False,
    }


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("model", ""),
        ("model", "  "),
        ("model", 42),
        ("max_tokens", None),
        ("max_tokens", 0),
        ("max_tokens", 1.5),
        ("max_tokens", True),
        ("max_tokens", 2**63),
        ("temperature", None),
        ("temperature", -0.1),
        ("temperature", 1.1),
        ("temperature", float("nan")),
        ("temperature", False),
        ("json_prefill", None),
        ("json_prefill", "yes"),
    ],
)
def test_invalid_setup_and_overrides_fail_before_the_request(key, value):
    with pytest.raises(ValueError, match=key):
        AnthropicChatModelSetup("server", **{key: value})

    connection = AnthropicChatModelConnection("test-key")
    connection._client = MagicMock()
    args = {"model": "claude-sonnet-4-6", "max_tokens": 128, key: value}
    with pytest.raises(ValueError, match=key):
        connection.chat([ChatMessage.user("hi")], **args)
    connection.client.messages.create.assert_not_called()


@pytest.mark.parametrize(
    ("key", "options"),
    [
        ("model", {"model": None}),
        ("model", {"extra_body": {"model": "claude-opus-4-7"}}),
        ("max_tokens", {"extra_body": {"max_tokens": 0}}),
        ("json_prefill", {"extra_body": {"json_prefill": True}}),
        ("temperature", {"extra_body": {"temperature": 1.1}}),
        ("temperature", {"temperature": None, "extra_body": {"temperature": 0.5}}),
    ],
)
def test_rejects_invalid_request_options(key, options):
    connection = AnthropicChatModelConnection("test-key")
    connection._client = MagicMock()
    with pytest.raises(ValueError, match=key):
        connection.chat([ChatMessage.user("hi")], **options)
    connection.client.messages.create.assert_not_called()


@pytest.fixture
def requests_sent(monkeypatch):
    """Record the real SDK's request headers and JSON without contacting Anthropic."""
    sent = []

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            sent.append((self.headers, body))
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(
                b'{"id":"msg_test","type":"message","role":"assistant",'
                b'"model":"claude-sonnet-4-6","content":[{"type":"text","text":"ok"}],'
                b'"usage":{"input_tokens":1,"output_tokens":1},"stop_reason":"end_turn"}'
            )

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        monkeypatch.setenv(
            "ANTHROPIC_BASE_URL", f"http://127.0.0.1:{server.server_port}"
        )
        monkeypatch.setenv("NO_PROXY", "127.0.0.1")
        thread = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05})
        thread.start()
        try:
            yield sent
        finally:
            server.shutdown()
            thread.join()


def test_yaml_options_and_per_call_overrides_reach_the_sdk(
    tmp_path: Path, requests_sent
):
    source = tmp_path / "anthropic.yaml"
    source.write_text(
        """\
chat_model_connections:
  - name: server
    clazz: anthropic
    api_key: test-key
    max_retries: 0
    timeout: 1.5
chat_model_setups:
  - name: chat
    clazz: anthropic
    connection: server
    model: claude-sonnet-4-5
    max_tokens: "256"
    temperature: 0
    json_prefill: true
"""
    )
    _, resources, _ = build_agents(source)
    server = resources[ResourceType.CHAT_MODEL_CONNECTION]["server"]
    chat = resources[ResourceType.CHAT_MODEL]["chat"]
    context = MagicMock(spec=ResourceContext)
    connection = server.clazz(resource_context=context, **server.arguments)
    context.get_resource.return_value = connection
    setup = chat.clazz(resource_context=context, **chat.arguments)

    messages = [ChatMessage.user("hi")]
    setup.open()
    try:
        assert connection.client.max_retries == 0
        assert connection.client.timeout == 1.5
        setup.chat(messages, model="claude-sonnet-4-6", max_tokens=1, temperature=1)
        setup.chat(messages)
    finally:
        connection.close()

    (first_headers, first), (second_headers, second) = requests_sent
    assert first_headers["anthropic-version"] == "2023-06-01"
    assert second_headers["anthropic-version"] == "2023-06-01"
    assert first["model"] == "claude-sonnet-4-6"
    assert first["max_tokens"] == 1
    assert first["temperature"] == 1
    assert len(first["messages"]) == 1
    assert second["model"] == "claude-sonnet-4-5"
    assert second["max_tokens"] == 256
    assert second["temperature"] == 0
    assert second["messages"][-1] == {"role": "assistant", "content": "{"}
    assert "json_prefill" not in second


def test_sampling_respects_model_version_and_caller_options(requests_sent):
    connection = AnthropicChatModelConnection("test-key", max_retries=0)
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = AnthropicChatModelSetup("server", resource_context=context)
    setup.open()
    messages = [ChatMessage.user("hi")]
    body = {"temperature": 0.5, "top_k": 3, "stop_sequences": ["end"]}
    headers = {"Anthropic-Version": "2026-10-21", "X-Test": "hello"}
    try:
        setup.chat(messages)
        setup.chat(messages, extra_body=body, top_p=0.8)
        setup.chat(messages, extra_body=body, top_p=0.8, extra_headers=headers)
        setup.chat(messages, extra_body=body, top_p=0.8, model="claude-opus-4-7")
    finally:
        connection.close()

    (defaults, first), (_, second), (explicit, third), (_, fourth) = requests_sent
    assert defaults["anthropic-version"] == "2023-06-01"
    assert first["temperature"] == 0.1
    assert second["temperature"] == 0.5
    assert second["top_k"] == 3
    assert second["top_p"] == 0.8
    assert explicit.get_all("anthropic-version") == ["2026-10-21"]
    assert explicit["X-Test"] == "hello"
    for request in (third, fourth):
        assert request["stop_sequences"] == ["end"]
        assert not {"temperature", "top_k", "top_p"} & request.keys()
    assert body == {"temperature": 0.5, "top_k": 3, "stop_sequences": ["end"]}
    assert headers == {"Anthropic-Version": "2026-10-21", "X-Test": "hello"}
