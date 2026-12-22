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
from urllib.parse import parse_qs, urlsplit

import pytest
from anthropic import Anthropic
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
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.function import PythonFunction
from flink_agents.plan.resource_provider import PythonResourceProvider
from flink_agents.plan.tools.function_tool import FunctionTool


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("api_key", None),
        ("api_key", "  "),
        ("api_key", 42),
        ("base_url", "  "),
        ("base_url", 42),
        ("default_query", {"route": 1}),
        ("default_query", {1: "route"}),
        ("default_headers", "foo"),
        ("default_headers", {1: "foo"}),
        ("default_headers", {"": "foo"}),
        ("default_headers", {"x space": "foo"}),
        ("default_headers", {"x": 1}),
        ("default_headers", {"x": "one\rtwo"}),
        ("default_headers", {"x": "one\ntwo"}),
        ("default_headers", {"x": "one", "X": "two"}),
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


@pytest.mark.parametrize(
    "options",
    [{}, {"model": None}, {"model": "custom", "additional_kwargs": {"model": None}}],
)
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
        ("max_tokens", None),
        ("max_tokens", 0),
        ("max_tokens", 1.5),
        ("max_tokens", True),
        ("max_tokens", 2**63),
        ("extra_headers", {"X": "a", "x": "b"}),
        ("extra_headers", {"X": "a\nb"}),
        ("extra_query", {"route": 1}),
        ("timeout", -1),
        ("effort", "unlimited"),
        ("effort", 1),
        ("stop_sequences", "end"),
        ("stop_sequences", [1]),
        ("strict_tools", None),
        ("strict_tools", "yes"),
        ("json_prefill", True),
    ],
)
def test_rejects_invalid_setup_options(key, value):
    with pytest.raises(ValueError, match=key):
        AnthropicChatModelSetup("server", **{key: value})


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("model", None),
        ("extra_headers", {"X": "a", "x": "b"}),
        ("extra_headers", {"X": "a\nb"}),
        ("extra_query", {"route": 1}),
        ("timeout", -1),
        ("effort", "maximum"),
        ("stop_sequences", "END"),
        ("output_config", "invalid"),
    ],
)
def test_rejects_invalid_call_options_before_connection(key, value):
    setup = AnthropicChatModelSetup("server")
    connection = MagicMock(spec=AnthropicChatModelConnection)
    setup._resolved_connection = connection
    with pytest.raises(ValueError, match=key):
        setup.chat([], tools=[], **{key: value})
    connection.chat.assert_not_called()


@pytest.mark.parametrize(
    ("key", "options"),
    [
        ("model", {"model": None}),
        ("model", {"extra_body": {"model": "claude-opus-4-7"}}),
        ("max_tokens", {"extra_body": {"max_tokens": 0}}),
        ("json_prefill", {"extra_body": {"json_prefill": True}}),
        ("messages", {"extra_body": {"messages": []}}),
        ("tools", {"extra_body": {"tools": []}}),
        ("effort", {"extra_body": {"effort": "unknown"}}),
        ("stop_sequences", {"extra_body": {"stop_sequences": [1]}}),
        ("output_config", {"extra_body": {"output_config": {0: "invalid"}}}),
    ],
)
def test_rejects_invalid_request_options(key, options):
    connection = AnthropicChatModelConnection("test-key")
    connection._client = MagicMock()
    with pytest.raises(ValueError, match=key):
        connection.chat(
            [ChatMessage.user("hi")], **{"model": "claude-sonnet-4-6", **options}
        )
    connection.client.messages.create.assert_not_called()


@pytest.mark.parametrize(
    "extra",
    [
        {"max_tokens": -1},
        {"output_config": {1: "invalid"}},
        {"system": "override"},
        {"json_prefill": False},
    ],
)
def test_rejects_invalid_additional_kwargs(extra):
    key = next(iter(extra))
    with pytest.raises(ValueError, match=key):
        AnthropicChatModelSetup("server", additional_kwargs=extra)


def test_flat_overrides_apply_to_one_request():
    setup = AnthropicChatModelSetup(
        "server",
        model=" ",
        max_tokens=0,
        effort="invalid",
        stop_sequences=[1],
        additional_kwargs={
            "model": "claude-opus-4-7",
            "max_tokens": "32",
            "strict_tools": True,
            "effort": "low",
            "stop_sequences": None,
            "thinking": {"type": "enabled", "budget_tokens": 16},
        },
    )
    connection = MagicMock(spec=AnthropicChatModelConnection)
    setup._resolved_connection = connection
    messages = [ChatMessage.user("hi")]
    initial = setup.model_kwargs
    assert initial == {
        "model": "claude-opus-4-7",
        "max_tokens": 32,
        "strict_tools": True,
        "effort": "low",
        "thinking": {"type": "enabled", "budget_tokens": 16},
    }
    setup.chat(
        messages, tools=[], max_tokens="64", effort=None, thinking={"type": "disabled"}
    )
    expected = {
        **initial,
        "max_tokens": 64,
        "effort": None,
        "thinking": {"type": "disabled"},
    }
    connection.chat.assert_called_with(messages, tools=[], **expected)
    setup.chat(messages, tools=[])
    connection.chat.assert_called_with(messages, tools=[], **initial)


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("temperature", 0.1),
        ("top_k", 3),
        ("top_p", 0.8),
        ("default_headers", {"X-Gateway-Tenant": "tenant-a"}),
    ],
)
def test_setup_rejects_unknown_options(key, value):
    with pytest.raises(ValueError, match=key):
        AnthropicChatModelSetup("server", **{key: value})


@pytest.fixture
def request_paths():
    return []


@pytest.fixture
def endpoint(monkeypatch, request_paths):
    """Record the SDK requests on a loopback HTTP server."""
    sent = []

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            request_paths.append(self.path)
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
        monkeypatch.delenv("ANTHROPIC_CUSTOM_HEADERS", raising=False)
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
    default_headers:
      X-Gateway-Tenant: tenant-a
    max_retries: 0
    timeout: 1.5
chat_model_setups:
  - name: chat
    clazz: anthropic
    connection: server
    model: claude-opus-4-6
    max_tokens: "256"
    strict_tools: true
    effort: invalid
    stop_sequences: [123]
    additional_kwargs:
      thinking:
        type: adaptive
      cache_control:
        type: ephemeral
      effort: high
      stop_sequences: [END]
      output_config:
        effort: low
"""
    )
    _, resources, _ = build_agents(source)
    server = resources[ResourceType.CHAT_MODEL_CONNECTION]["server"]
    chat = resources[ResourceType.CHAT_MODEL]["chat"]
    context = MagicMock(spec=ResourceContext)
    config = AgentConfiguration()
    connection = PythonResourceProvider.get("server", server).provide(context, config)
    context.get_resource.return_value = connection
    setup = PythonResourceProvider.get("chat", chat).provide(context, config)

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

    for headers, body in sent:
        assert headers.get_all("X-Gateway-Tenant") == ["tenant-a"]
        assert "default_headers" not in body
    (_, first), (_, second) = sent
    assert first["model"] == "claude-sonnet-4-6"
    assert first["max_tokens"] == 1
    assert first["stop_sequences"] == []
    assert first["thinking"] == {"type": "disabled"}
    assert first["output_config"] == {"effort": "xhigh"}
    assert "strict" not in first["tools"][0]
    assert second["model"] == "claude-opus-4-6"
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
            **extras,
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


@pytest.mark.parametrize("options", [{}, {"default_headers": {}}])
def test_sdk_defaults(endpoint, monkeypatch, options):
    url, sent = endpoint
    monkeypatch.setenv("ANTHROPIC_BASE_URL", url)
    connection = AnthropicChatModelConnection("test-key", max_retries=0, **options)
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = AnthropicChatModelSetup("server", resource_context=context)
    setup.open()
    try:
        setup.chat([ChatMessage.user("hi")])
    finally:
        connection.close()

    headers, body = sent[0]
    with Anthropic(api_key="test-key") as client:
        assert headers.get_all("anthropic-version") == [
            client.default_headers["anthropic-version"]
        ]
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
        & body.keys()
    )
    assert len(body["messages"]) == 1


def test_default_headers_and_legacy_body_parameters(endpoint):
    url, sent = endpoint
    headers = {"Anthropic-Version": "2023-06-01", "X-Gateway-Tenant": "tenant-a"}
    connection = AnthropicChatModelConnection(
        "test-key", base_url=url, max_retries=0, default_headers=headers
    )
    headers.clear()
    extras = {"temperature": 0.5, "top_k": 3, "top_p": 0.8}
    messages = [ChatMessage.user("hi")]
    options = {"model": "claude-sonnet-4-6", "max_tokens": 32}
    try:
        connection.chat(
            messages,
            **options,
            **extras,
            extra_headers={"X-Gateway-Tenant": "tenant-b"},
        )
        connection.chat(messages, **options)
    finally:
        connection.close()

    (first_headers, first), (second_headers, second) = sent
    for request_headers in (first_headers, second_headers):
        assert request_headers.get_all("anthropic-version") == ["2023-06-01"]
    assert first_headers.get_all("X-Gateway-Tenant") == ["tenant-b"]
    assert second_headers.get_all("X-Gateway-Tenant") == ["tenant-a"]
    assert first["temperature"] == 0.5
    assert first["top_k"] == 3
    assert first["top_p"] == 0.8
    assert extras == {"temperature": 0.5, "top_k": 3, "top_p": 0.8}
    assert not extras.keys() & second.keys()


def test_setup_extra_body_respects_flat_call_overrides(endpoint):
    url, sent = endpoint
    connection = AnthropicChatModelConnection("test-key", base_url=url, max_retries=0)
    options = {
        "extra_body": {
            "thinking": {"type": "adaptive"},
            "cache_control": {"type": "ephemeral"},
        }
    }
    before = deepcopy(options)
    setup = AnthropicChatModelSetup("server", additional_kwargs=options)
    setup._resolved_connection = connection
    messages = [ChatMessage.user("hi")]
    try:
        setup.chat(messages, tools=[], thinking={"type": "disabled"})
        setup.chat(messages, tools=[])
    finally:
        connection.close()

    (_, first), (_, second) = sent
    assert first["thinking"] == {"type": "disabled"}
    assert second["thinking"] == {"type": "adaptive"}
    for body in (first, second):
        assert body["cache_control"] == {"type": "ephemeral"}
        assert "extra_body" not in body
    assert setup.additional_kwargs == options == before


@pytest.mark.parametrize("at_setup", [True, False])
def test_extra_body_tool_choice_only_sent_with_tools(endpoint, at_setup):
    url, sent = endpoint
    connection = AnthropicChatModelConnection("test-key", base_url=url, max_retries=0)
    choice = {"type": "tool", "name": _add.__name__}
    options = {"extra_body": {"tool_choice": choice, "custom_option": True}}
    before = deepcopy(options)
    setup = AnthropicChatModelSetup(
        "server", additional_kwargs=options if at_setup else {}
    )
    setup._resolved_connection = connection
    messages = [ChatMessage.user("hi")]
    tools = [FunctionTool(func=PythonFunction.from_callable(_add))]
    overrides = {} if at_setup else options
    try:
        setup.chat(messages, tools=[], **overrides)
        setup.chat(messages, tools=tools, **overrides)
    finally:
        connection.close()

    (_, first), (_, second) = sent
    assert "tools" not in first
    assert "tool_choice" not in first
    assert second["tool_choice"] == choice
    assert second["tools"][0]["name"] == choice["name"]
    assert first["custom_option"] is second["custom_option"] is True
    assert options == before


def test_call_extra_body_and_sdk_controls_remain_request_local(endpoint, request_paths):
    url, sent = endpoint
    connection = AnthropicChatModelConnection("test-key", base_url=url, max_retries=0)
    setup = AnthropicChatModelSetup("server", additional_kwargs={"custom_option": 1})
    setup._resolved_connection = connection
    messages = [ChatMessage.user("hi")]
    try:
        setup.chat(
            messages,
            tools=[],
            custom_option=2,
            extra_body={"custom_option": 3},
            extra_headers={"X-Gateway": "tenant"},
            extra_query={"route": "fast"},
        )
        setup.chat(messages, tools=[])
    finally:
        connection.close()

    (headers, first), (defaults, second) = sent
    assert first["custom_option"] == 3
    assert second["custom_option"] == 1
    assert headers["X-Gateway"] == "tenant"
    assert "X-Gateway" not in defaults
    assert request_paths == ["/v1/messages?route=fast", "/v1/messages"]
    for body in (first, second):
        assert not {"extra_body", "extra_headers", "extra_query"} & body.keys()


def test_http_options_and_body_fields_are_request_local(endpoint, request_paths):
    url, sent = endpoint
    connection = AnthropicChatModelConnection(
        "test-key",
        base_url=url,
        max_retries=0,
        timeout=5,
        default_headers={"X-Route": "default", "X-Keep": "yes"},
        default_query={"route": "default", "keep": "yes"},
    )
    setup = AnthropicChatModelSetup(
        "server",
        extra_headers={"X-Route": "ignored"},
        timeout=2,
        extra_query={"route": "setup", "local": "yes"},
        additional_kwargs={
            "extra_headers": {"X-Route": "setup", "X-Local": "yes"},
            "custom": {"nested": [1]},
        },
    )
    setup._resolved_connection = connection
    messages = [ChatMessage.user("hi")]
    timeouts = []
    connection.client._client.event_hooks["request"].append(
        lambda request: timeouts.append(request.extensions["timeout"]["read"])
    )
    try:
        setup.chat(
            messages,
            tools=[],
            extra_headers={"x-route": "call"},
            extra_query={"route": "call"},
            timeout=0,
            custom={"nested": [2]},
        )
        setup.chat(
            messages, tools=[], extra_headers=None, extra_query=None, timeout=None
        )
        setup.chat(messages, tools=[])
    finally:
        connection.close()

    assert timeouts == [None, 5, 2]
    assert [h.get_all("X-Route") for h, _ in sent] == [["call"], ["default"], ["setup"]]
    assert [h.get("X-Local") for h, _ in sent] == [None, None, "yes"]
    assert [b["custom"] for _, b in sent] == [
        {"nested": [2]},
        {"nested": [1]},
        {"nested": [1]},
    ]
    assert [parse_qs(urlsplit(path).query) for path in request_paths] == [
        {"route": ["call"], "keep": ["yes"]},
        {"route": ["default"], "keep": ["yes"]},
        {"route": ["setup"], "keep": ["yes"], "local": ["yes"]},
    ]
    for headers, body in sent:
        assert headers["X-Keep"] == "yes"
        assert (
            not {"extra_headers", "extra_query", "timeout", "default_query"}
            & body.keys()
        )


def test_native_output_probe_uses_tool_free_request_parameters():
    body = {"tool_choice": {"type": "auto"}, "custom_option": True}
    setup = AnthropicChatModelSetup("server", additional_kwargs={"extra_body": body})
    connection = MagicMock(spec=AnthropicChatModelConnection)
    setup._resolved_connection = connection
    schema = OutputSchema(output_schema=_Answer)
    setup.will_apply_native_structured_output(schema)
    probed = connection.supports_native_structured_output.call_args.args[2]
    assert probed["extra_body"] == {"custom_option": True}
    assert setup.model_kwargs["extra_body"]["tool_choice"] == {"type": "auto"}
