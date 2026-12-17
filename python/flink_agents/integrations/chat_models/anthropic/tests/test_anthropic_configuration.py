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
from copy import deepcopy
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from threading import Thread
from unittest.mock import MagicMock

import pytest
from pydantic import BaseModel

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.resource import ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.yaml.loader import build_agents
from flink_agents.integrations.chat_models.anthropic.anthropic_chat_model import (
    AnthropicChatModelConnection,
    AnthropicChatModelSetup,
)
from flink_agents.plan.function import PythonFunction
from flink_agents.plan.tools.function_tool import FunctionTool


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("api_key", None),
        ("api_key", "  "),
        ("api_key", 42),
        ("base_url", "  "),
        ("base_url", 42),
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
        "strict_tools": False,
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
        ("effort", "unlimited"),
        ("effort", 1),
        ("stop_sequences", "end"),
        ("stop_sequences", [1]),
        ("strict_tools", None),
        ("strict_tools", "yes"),
        ("additional_kwargs", None),
        ("additional_kwargs", "foo"),
        ("additional_kwargs", {1: "foo"}),
        ("json_prefill", True),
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
        ("output_config", {"output_config": "invalid"}),
        ("output_config", {"extra_body": {"output_config": {0: "invalid"}}}),
    ],
)
def test_rejects_invalid_request_options(key, options):
    connection = AnthropicChatModelConnection("test-key")
    connection._client = MagicMock()
    with pytest.raises(ValueError, match=key):
        connection.chat([ChatMessage.user("hi")], **options)
    connection.client.messages.create.assert_not_called()


@pytest.mark.parametrize(
    "extra",
    [
        {"effort": "unknown"},
        {"effort": None},
        {"stop_sequences": [1]},
        {"stop_sequences": None},
        {"output_config": "invalid"},
        {"output_config": {1: "invalid"}},
        {"model": "test"},
        {"max_tokens": 10},
        {"messages": []},
        {"system": "override"},
        {"tools": []},
        {"strict_tools": True},
        {"json_prefill": False},
    ],
)
def test_rejects_invalid_additional_kwargs(extra):
    key = next(iter(extra))
    with pytest.raises(ValueError, match=key):
        AnthropicChatModelSetup("server", additional_kwargs=extra)
    with pytest.raises(ValueError, match=key):
        AnthropicChatModelConnection("test-key").chat(
            [ChatMessage.user("hi")], additional_kwargs=extra
        )


def test_temperature_is_no_longer_a_setup_option():
    with pytest.raises(ValueError, match="temperature"):
        AnthropicChatModelSetup("server", temperature=0.1)


def test_setup_copies_nested_arguments_and_stop_sequences():
    stops = ["end"]
    extras = {"output_config": {"effort": "low"}, "thinking": {"type": "adaptive"}}
    setup = AnthropicChatModelSetup(
        "server", additional_kwargs=extras, stop_sequences=stops
    )
    stops.clear()
    extras["output_config"].clear()
    params = setup.model_kwargs
    params["stop_sequences"].append("changed")
    params["additional_kwargs"]["thinking"].clear()
    assert setup.model_kwargs["stop_sequences"] == ["end"]
    assert setup.model_kwargs["additional_kwargs"] == {
        "output_config": {"effort": "low"},
        "thinking": {"type": "adaptive"},
    }


@pytest.fixture
def endpoint(monkeypatch):
    """Record the SDK requests on a loopback HTTP server."""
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
        monkeypatch.setenv("ANTHROPIC_BASE_URL", "http://127.0.0.1:1")
        monkeypatch.setenv("NO_PROXY", "127.0.0.1")
        thread = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05})
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}", sent
        finally:
            server.shutdown()
            thread.join()


class _Answer(BaseModel):
    verdict: str


def _add(a: int) -> int:
    """Add one to a number."""
    return a + 1


def test_yaml_options_and_per_call_overrides_reach_the_sdk(tmp_path: Path, endpoint):
    url, sent = endpoint
    source = tmp_path / "anthropic.yaml"
    source.write_text(
        f"""\
chat_model_connections:
  - name: server
    clazz: anthropic
    api_key: test-key
    base_url: {url}
    max_retries: 0
    timeout: 1.5
chat_model_setups:
  - name: chat
    clazz: anthropic
    connection: server
    model: claude-sonnet-4-5
    max_tokens: "256"
    strict_tools: true
    effort: high
    stop_sequences: [END]
    additional_kwargs:
      thinking:
        type: adaptive
      cache_control:
        type: ephemeral
      stop_sequences: [legacy]
      output_config:
        effort: low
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
    tools = [FunctionTool(func=PythonFunction.from_callable(_add))]
    schema = OutputSchema(output_schema=_Answer)
    setup.open()
    try:
        assert connection.client.max_retries == 0
        assert connection.client.timeout == 1.5
        setup.chat(
            messages,
            tools=tools,
            model="claude-sonnet-4-6",
            max_tokens=1,
            strict_tools=False,
            effort="xhigh",
            stop_sequences=[],
            thinking={"type": "disabled"},
        )
        setup.chat(messages, tools=tools, output_schema=schema)
    finally:
        connection.close()

    (_, first), (_, second) = sent
    assert first["model"] == "claude-sonnet-4-6"
    assert first["max_tokens"] == 1
    assert first["stop_sequences"] == []
    assert first["thinking"] == {"type": "disabled"}
    assert first["output_config"] == {"effort": "xhigh"}
    assert "strict" not in first["tools"][0]
    assert second["model"] == "claude-sonnet-4-5"
    assert second["max_tokens"] == 256
    assert second["stop_sequences"] == ["END"]
    assert second["tools"][0]["strict"] is True
    assert second["thinking"] == {"type": "adaptive"}
    assert second["cache_control"] == {"type": "ephemeral"}
    assert second["output_config"]["effort"] == "high"
    assert "verdict" in second["output_config"]["format"]["schema"]["properties"]
    assert not {"strict_tools", "effort", "additional_kwargs"} & second.keys()


def test_passthrough_and_generated_format_share_output_config(endpoint):
    url, sent = endpoint
    connection = AnthropicChatModelConnection("test-key", base_url=url, max_retries=0)
    extras = {
        "effort": "high",
        "output_config": {"effort": "low", "custom_option": "keep"},
        "stop_sequences": ["END"],
    }
    before = deepcopy(extras)
    try:
        connection.chat(
            [ChatMessage.user("hi")],
            model="claude-sonnet-4-6",
            max_tokens=32,
            additional_kwargs=extras,
            output_schema=OutputSchema(output_schema=_Answer),
        )
    finally:
        connection.close()
    _, body = sent[0]
    assert body["stop_sequences"] == ["END"]
    config = body["output_config"]
    assert config["effort"] == "high"
    assert config["custom_option"] == "keep"
    assert config["format"]["type"] == "json_schema"
    assert "verdict" in config["format"]["schema"]["properties"]
    assert extras == before


def test_sdk_defaults_and_explicit_legacy_sampling(endpoint, monkeypatch):
    url, sent = endpoint
    monkeypatch.setenv("ANTHROPIC_BASE_URL", url)
    connection = AnthropicChatModelConnection("test-key", max_retries=0)
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = AnthropicChatModelSetup("server", resource_context=context)
    setup.open()
    messages = [ChatMessage.user("hi")]
    connection_version = connection.client.default_headers["anthropic-version"]
    extras = {"temperature": 0.5, "top_k": 3}
    headers = {"Anthropic-Version": "2023-06-01"}
    try:
        setup.chat(messages)
        setup.chat(messages, additional_kwargs=extras, top_p=0.8, extra_headers=headers)
    finally:
        connection.close()

    (defaults, first), (explicit, second) = sent
    assert defaults["anthropic-version"] == connection_version
    assert (
        not {
            "temperature",
            "top_p",
            "top_k",
            "stop_sequences",
            "effort",
            "output_config",
            "json_prefill",
        }
        & first.keys()
    )
    assert len(first["messages"]) == 1
    assert explicit.get_all("anthropic-version") == ["2023-06-01"]
    assert second["temperature"] == 0.5
    assert second["top_k"] == 3
    assert second["top_p"] == 0.8
    assert extras == {"temperature": 0.5, "top_k": 3}
    assert headers == {"Anthropic-Version": "2023-06-01"}


def test_explicit_sampling_body_fields_win_over_legacy_call_arguments(endpoint):
    url, sent = endpoint
    connection = AnthropicChatModelConnection("test-key", base_url=url, max_retries=0)
    body = {"temperature": 0.0}
    try:
        connection.chat(
            [ChatMessage.user("hi")],
            model="claude-sonnet-4-6",
            max_tokens=32,
            temperature=0.1,
            top_p=None,
            top_k=4,
            additional_kwargs={"temperature": 0.5, "top_p": 0.8},
            extra_body=body,
            extra_headers={"anthropic-version": "2023-06-01"},
        )
    finally:
        connection.close()

    _, request = sent[0]
    assert request["temperature"] == 0.0
    assert request["top_p"] == 0.8
    assert request["top_k"] == 4
    assert body == {"temperature": 0.0}
