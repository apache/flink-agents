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
"""MCP declarations and effective settings shared with the Java integration."""

import asyncio
import json
from datetime import timedelta
from typing import Any, get_args, get_type_hints
from unittest.mock import patch

import httpx
import pytest
from pydantic import ValidationError

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.configuration import NumericRange
from flink_agents.api.resource import ResourceName, ResourceType
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental
from flink_agents.api.yaml.aliases import resolve_clazz
from flink_agents.integrations.mcp.auth import (
    ApiKeyAuth,
    BasicAuth,
    BearerTokenAuth,
    MCPAuth,
)
from flink_agents.integrations.mcp.mcp import MCPServer, MCPServerConfiguration

ENDPOINT = "http://localhost/mcp"


def test_mcp_declarations() -> None:
    config = MCPServerConfiguration
    marker = Experimental(since=V1_0_0)
    assert vars(config)["__flink_agents_stability__"] == marker
    assert config.RESOURCE_NAME == ResourceName.MCP_SERVER
    name = get_type_hints(ResourceName, include_extras=True)["MCP_SERVER"]
    assert get_args(name) == (str, marker)
    assert resolve_clazz("mcp", ResourceType.MCP_SERVER) == config.RESOURCE_NAME
    with pytest.raises(ValueError, match="mcp"):
        resolve_clazz("mcp", ResourceType.MCP_SERVER, "java")

    shared = {
        "endpoint": (str, None),
        "headers": (dict, None),
        "auth": (MCPAuth, None),
        "timeout": (timedelta, timedelta(seconds=30)),
        "max_retries": (int, 3),
        "initial_backoff": (timedelta, timedelta(milliseconds=100)),
        "max_backoff": (timedelta, timedelta(seconds=10)),
    }
    expected = {**shared, "sse_read_timeout": (timedelta, timedelta(minutes=5))}
    hints = get_type_hints(config, include_extras=True)
    declared = {}
    for name, option in vars(config).items():
        if not isinstance(option, ResourceOption):
            continue
        key = option.get_key()
        assert key not in declared
        declared[key] = (option.get_type(), option.get_default_value())
        assert option.is_required() == (key == "endpoint")
        assert option.get_description().strip()
        if option.get_type() is timedelta:
            assert "milliseconds" in option.get_description()
        assert option.get_constraint() == (
            NumericRange.closed(0, 2**31 - 2) if key == "max_retries" else None
        )
        # Unmarked class variables inherit the configuration's lifecycle.
        assert get_args(hints[name]) == (ResourceOption[option.get_type()],)
    assert declared == expected


@pytest.mark.parametrize(
    "endpoint",
    [
        None,
        1,
        " ",
        "ftp://host",
        "http:///path",
        "http://:123",
        "http://host:70000",
        "http://127.0.0.1/m\x00cp",
        "http://127.0.0.1/m\x7fcp",
    ],
)
def test_endpoint_validation(endpoint: Any) -> None:
    with pytest.raises(ValueError, match="endpoint"):
        MCPServer(endpoint=endpoint)


def test_missing_endpoint_does_not_echo_headers() -> None:
    with pytest.raises(ValueError, match="endpoint") as error:
        MCPServerConfiguration.from_arguments({"headers": {"Authorization": "sensitive"}})
    assert "sensitive" not in str(error.value)


@pytest.mark.parametrize(
    "auth",
    [
        {"authType": "basic", "password": "sensitive"},
        {"authType": "api_key", "headerName": False, "apiKey": "sensitive"},
        {"authType": "bearer", "token": ["sensitive"]},
        {"authType": "sensitive"},
        {"authType": "custom", "factory": "sensitive"},
    ],
)
def test_auth_errors_do_not_echo_values(auth: dict) -> None:
    with pytest.raises(ValidationError) as error:
        MCPServer.model_validate_json(json.dumps({"endpoint": ENDPOINT, "auth": auth}))
    assert "sensitive" not in str(error.value)
    assert "sensitive" not in error.value.json()


@pytest.mark.parametrize(
    "auth",
    [
        {"authType": "bearer", "token": "sensitive"},
        {"authType": "basic", "username": "u", "password": "sensitive"},
        {"authType": "api_key", "headerName": "X-Key", "apiKey": "sensitive"},
    ],
)
def test_builtin_auth_rejects_unknown_fields(auth: dict) -> None:
    assert MCPServer(endpoint=ENDPOINT, auth=auth).auth.to_httpx_auth() is not None
    with pytest.raises(ValidationError) as error:
        MCPServer.model_validate_json(
            json.dumps({"endpoint": ENDPOINT, "auth": {**auth, "typo": "sensitive"}})
        )
    assert "typo" in str(error.value)
    assert "sensitive" not in str(error.value)


def test_retry_limits_fit_both_retry_loops() -> None:
    # Java counts attempts in an int, so the final attempt must still fit.
    assert MCPServer(endpoint=ENDPOINT, max_retries=2**31 - 2).max_retries == 2**31 - 2
    # timedelta ends just below 1,000,000,000 days.
    longest = timedelta(days=999_999_999, seconds=86_399, milliseconds=999)
    for backoff in (longest, 86_399_999_999_999_999, "86399999999999999"):
        server = MCPServer(endpoint=ENDPOINT, initial_backoff=backoff, max_backoff=backoff)
        assert server.max_backoff == longest
    for key in ("initial_backoff", "max_backoff"):
        for too_long in (86_400_000_000_000_000, "1000000000 d"):
            with pytest.raises(ValueError, match=key):
                MCPServer(endpoint=ENDPOINT, **{key: too_long})


def test_longest_backoff_window_retries_without_overflow() -> None:
    longest = timedelta(days=999_999_999, seconds=86_399, milliseconds=999)
    server = MCPServer(
        endpoint=ENDPOINT, max_retries=1, initial_backoff=longest, max_backoff=longest
    )
    calls: list[str] = []

    async def failing() -> None:
        calls.append("call")
        msg = "Connection refused"
        raise httpx.ConnectError(msg)

    async def fake_sleep(delay: float) -> None:
        calls.append(f"sleep {delay}")

    with (
        patch("flink_agents.integrations.mcp.mcp.random.uniform", side_effect=max),
        patch("flink_agents.integrations.mcp.mcp.asyncio.sleep", fake_sleep),
        pytest.raises(httpx.ConnectError),
    ):
        asyncio.run(server._execute_with_retry(failing, "probe"))
    assert calls == ["call", f"sleep {longest.total_seconds()}", "call"]


def test_header_text_rejects_control_characters() -> None:
    tab = {"X-Trace": "a\tb"}
    assert MCPServer(endpoint=ENDPOINT, headers=tab).headers == tab
    for text in ("\n", "\r", "\x00", "\x1f", "\x7f"):
        for headers in ({"X-Trace": "sensitive" + text}, {"X-Trace" + text: "sensitive"}):
            with pytest.raises(ValueError, match="headers") as error:
                MCPServer(endpoint=ENDPOINT, headers=headers)
            assert "sensitive" not in str(error.value)
        for auth in (
            BearerTokenAuth(token="sensitive" + text),
            ApiKeyAuth(header_name="X-Key", api_key="sensitive" + text),
            ApiKeyAuth(header_name="X-Key" + text, api_key="sensitive"),
        ):
            with pytest.raises(ValueError, match="auth") as error:
                MCPServer(endpoint=ENDPOINT, auth=auth)
            assert "sensitive" not in str(error.value)
    # Basic credentials are Base64-encoded before they reach a header.
    basic = BasicAuth(username="a\nb", password="c")
    assert MCPServer(endpoint=ENDPOINT, auth=basic).auth == basic


def test_headers_are_isolated() -> None:
    assert MCPServer(endpoint=ENDPOINT, headers=None, auth=None).headers is None
    headers = {"X-Trace": "1"}
    first = MCPServer(endpoint=ENDPOINT, headers=headers)
    second = MCPServer(endpoint=ENDPOINT, headers=headers)
    headers.clear()
    assert first.headers == {"X-Trace": "1"}
    first.headers.clear()
    assert second.headers == {"X-Trace": "1"}
    with pytest.raises(ValueError, match="headers"):
        MCPServer(endpoint=ENDPOINT, headers={1: "value"})


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("unknown", 1),
        ("initial_backoff", "11 s"),
        ("max_backoff", 99),
        ("initial_backoff", "1500 us"),
        ("max_backoff", timedelta(microseconds=100_001)),
        ("max_retries", 2**31 - 1),
        ("max_retries", "2147483647"),
        ("max_retries", "2147483648"),
        ("max_retries", "1_0"),
        ("max_retries", " 7"),
    ],
)
def test_invalid_settings(key: str, value: Any) -> None:
    with pytest.raises(ValueError, match=key):
        MCPServer.model_validate({"endpoint": ENDPOINT, key: value})


@pytest.mark.parametrize(
    ("key", "alias"),
    [
        ("max_retries", "maxRetries"),
        ("initial_backoff", "initialBackoff"),
        ("max_backoff", "maxBackoff"),
    ],
)
def test_conflicting_spellings(key: str, alias: str) -> None:
    for first, second in ((key, alias), (alias, key)):
        with pytest.raises(ValueError, match=f"{key} and {alias}"):
            MCPServer.model_validate({first: 100, second: 200, "endpoint": ENDPOINT})


def test_legacy_json_and_canonical_output() -> None:
    legacy = {
        "endpoint": ENDPOINT,
        "maxRetries": "7",
        "initialBackoff": "200",
        "maxBackoff": "PT1S",
        "timeout": "500 us",
        "sse_read_timeout": "1500",
    }
    server = MCPServer.model_validate_json(json.dumps(legacy))
    assert server.max_retries == 7
    assert server.initial_backoff == timedelta(milliseconds=200)
    assert server.max_backoff == timedelta(seconds=1)
    assert server.timeout == timedelta(microseconds=500)
    assert server.sse_read_timeout == timedelta(milliseconds=1500)
    data = server.model_dump_json()
    assert "maxRetries" not in data
    assert json.loads(data)["max_retries"] == 7
    assert MCPServer.model_validate_json(data) == server
