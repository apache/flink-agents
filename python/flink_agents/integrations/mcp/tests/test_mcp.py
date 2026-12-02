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
import asyncio
import builtins
import json
import multiprocessing
import runpy
import time
from contextlib import asynccontextmanager
from datetime import timedelta
from pathlib import Path
from typing import AsyncIterator
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlparse

import anyio
import httpx
import pytest
from mcp.client.auth import OAuthClientProvider, TokenStorage
from mcp.client.session import ClientSession
from mcp.shared.auth import OAuthClientInformationFull, OAuthClientMetadata, OAuthToken
from mcp.shared.exceptions import McpError
from mcp.types import (
    BlobResourceContents,
    CallToolResult,
    EmbeddedResource,
    ErrorData,
    GetPromptResult,
    ListPromptsResult,
    ListToolsResult,
    PromptMessage,
    ResourceLink,
    ServerCapabilities,
    TextContent,
    TextResourceContents,
)
from mcp.types import (
    Prompt as McpPromptSchema,
)
from mcp.types import (
    Tool as McpToolSchema,
)
from pydantic import AnyUrl

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.resource import ResourceDescriptor, ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.tools import ToolResponse
from flink_agents.api.tools.tool import ToolMetadata
from flink_agents.api.trace import ToolExecutionMetadataKeys
from flink_agents.integrations.mcp.mcp import MCPServer, MCPTool
from flink_agents.plan.actions.tool_result_utils import to_tool_response
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.resource_provider import PythonResourceProvider


def run_server() -> None:
    runpy.run_path(f"{current_dir}/mcp_server.py")


current_dir = Path(__file__).parent


def test_mcp() -> None:
    process = multiprocessing.Process(target=run_server)
    process.start()
    time.sleep(5)

    mcp_server = MCPServer(endpoint="http://127.0.0.1:8000/mcp")
    prompts = mcp_server.list_prompts()
    assert len(prompts) == 1
    prompt = prompts[0]
    assert prompt.name == "ask_sum"
    message = prompt.format_messages(role=MessageRole.SYSTEM, a="1", b="2")
    assert [
        ChatMessage.of(
            MessageRole.USER,
            "Can you please calculate the sum of 1 and 2?",
        )
    ] == message
    tools = mcp_server.list_tools()
    assert len(tools) == 1
    tool = tools[0]
    assert tool.name == "add"

    process.kill()


class InMemoryTokenStorage(TokenStorage):
    """Demo In-memory token storage implementation."""

    def __init__(self) -> None:
        self.tokens: OAuthToken | None = None
        self.client_info: OAuthClientInformationFull | None = None

    async def get_tokens(self) -> OAuthToken | None:
        """Get stored tokens."""
        return self.tokens

    async def set_tokens(self, tokens: OAuthToken) -> None:
        """Store tokens."""
        self.tokens = tokens

    async def get_client_info(self) -> OAuthClientInformationFull | None:
        """Get stored client information."""
        return self.client_info

    async def set_client_info(self, client_info: OAuthClientInformationFull) -> None:
        """Store client information."""
        self.client_info = client_info


async def handle_redirect(auth_url: str) -> None:
    print(f"Visit: {auth_url}")


async def handle_callback() -> tuple[str, str | None]:
    callback_url = input("Paste callback URL: ")
    params = parse_qs(urlparse(callback_url).query)
    return params["code"][0], params.get("state", [None])[0]


def test_serialize_mcp_server() -> None:
    oauth_auth = OAuthClientProvider(
        server_url="http://localhost:8001",
        client_metadata=OAuthClientMetadata(
            client_name="Example MCP Client",
            redirect_uris=[AnyUrl("http://localhost:3000/callback")],
            grant_types=["authorization_code", "refresh_token"],
            response_types=["code"],
            scope="user",
        ),
        storage=InMemoryTokenStorage(),
        redirect_handler=handle_redirect,
        callback_handler=handle_callback,
    )
    mcp_server = MCPServer(
        endpoint="http://localhost:8080",
        auth=oauth_auth,
        timeout=timedelta(seconds=5),
    )
    data = mcp_server.model_dump_json(serialize_as_any=True)

    deserialized = mcp_server.model_validate_json(data)
    assert deserialized.endpoint == mcp_server.endpoint
    assert deserialized.timeout == mcp_server.timeout
    assert deserialized.auth.context.server_url == mcp_server.auth.context.server_url
    assert (
        deserialized.auth.context.client_metadata
        == mcp_server.auth.context.client_metadata
    )


def test_mcp_tool_roundtrip_preserves_metadata() -> None:
    metadata = ToolMetadata(
        name="add",
        description="Add two integers.",
        args_schema={
            "type": "object",
            "properties": {
                "a": {"type": "integer"},
                "b": {"type": "integer"},
            },
            "required": ["a", "b"],
        },
    )
    tool = MCPTool(
        metadata=metadata,
        mcp_server=MCPServer(endpoint="http://x"),
        mcp_server_name="calculator_server",
    )

    dumped = tool.model_dump()
    assert "metadata" in dumped, "serialized form must expose `metadata` key"
    assert "metadata_" not in dumped

    restored = MCPTool.model_validate(dumped)
    assert restored.metadata == metadata
    assert restored.name == "add"
    assert restored.mcp_server_name == "calculator_server"
    assert restored.get_tool_execution_metadata({}) == {
        ToolExecutionMetadataKeys.MCP_SERVER: "calculator_server"
    }


class _ProtocolErrorClientSession(ClientSession):
    async def call_tool(self, *args: object, **kwargs: object) -> CallToolResult:
        return CallToolResult(
            content=[TextContent(type="text", text="business failure")],
            isError=True,
        )


class _ProtocolErrorServer(MCPServer):
    @asynccontextmanager
    async def _get_session(self) -> AsyncIterator[ClientSession]:
        server_send, client_receive = anyio.create_memory_object_stream(1)
        client_send, server_receive = anyio.create_memory_object_stream(1)
        async with (
            server_send,
            client_receive,
            client_send,
            server_receive,
            _ProtocolErrorClientSession(client_receive, client_send) as session,
        ):
            yield session


class _ProtocolSuccessSession:
    async def call_tool(self, *args: object, **kwargs: object) -> CallToolResult:
        return CallToolResult(
            content=[TextContent(type="text", text="result")],
            isError=False,
        )


class _ProtocolSuccessServer(MCPServer):
    @asynccontextmanager
    async def _get_session(self) -> AsyncIterator[_ProtocolSuccessSession]:
        yield _ProtocolSuccessSession()


def test_mcp_protocol_error_maps_to_tool_failure() -> None:
    server = _ProtocolErrorServer(endpoint="http://localhost/mcp")

    with pytest.raises(RuntimeError, match="business failure"):
        asyncio.run(server.call_tool_async("lookup", query="flink"))

    tool = MCPTool(
        metadata=ToolMetadata(
            name="lookup",
            description="Lookup a value.",
            args_schema={"type": "object", "properties": {}},
        ),
        mcp_server=server,
    )
    response = tool.call(query="flink")

    assert isinstance(response, ToolResponse)
    assert response.is_error()
    assert "business failure" in response.error_message


def test_mcp_tool_success_preserves_raw_result() -> None:
    tool = MCPTool(
        metadata=ToolMetadata(
            name="lookup",
            description="Lookup a value.",
            args_schema={"type": "object", "properties": {}},
        ),
        mcp_server=_ProtocolSuccessServer(endpoint="http://localhost/mcp"),
    )

    assert tool.call(query="flink") == ["result"]


@pytest.mark.parametrize(
    "content_item",
    [
        EmbeddedResource(
            type="resource",
            resource=TextResourceContents(uri="file:///report.txt", text="report"),
        ),
        EmbeddedResource(
            type="resource",
            resource=BlobResourceContents(uri="file:///report.bin", blob="/wA="),
        ),
        ResourceLink(type="resource_link", uri="file:///report.txt", name="report"),
    ],
    ids=["text-resource", "blob-resource", "resource-link"],
)
def test_mcp_resource_result_converts_to_tool_response(
    content_item: EmbeddedResource | ResourceLink,
) -> None:
    class ResourceSession:
        async def call_tool(self, *args: object, **kwargs: object) -> CallToolResult:
            return CallToolResult(content=[content_item], isError=False)

    @asynccontextmanager
    async def get_session(server: MCPServer) -> AsyncIterator[ResourceSession]:
        yield ResourceSession()

    tool = MCPTool(
        metadata=ToolMetadata(
            name="lookup",
            description="Return a resource.",
            args_schema={"type": "object", "properties": {}},
        ),
        mcp_server=MCPServer(endpoint="http://localhost/mcp"),
    )
    with patch.object(MCPServer, "_get_session", get_session):
        response = to_tool_response(tool.call())

    assert not response.is_error()
    result = json.loads(response.get_text())
    if isinstance(content_item, EmbeddedResource):
        expected = {"type": "resource", "uri": str(content_item.resource.uri)}
        if isinstance(content_item.resource, TextResourceContents):
            expected["text"] = content_item.resource.text
        else:
            expected["blob"] = content_item.resource.blob
    else:
        expected = content_item.model_dump(mode="json")
    assert result == [expected]


@pytest.mark.parametrize(
    "value", [timedelta(microseconds=1500), "1500 us", "PT0.0015S", 1500]
)
def test_duration_timeouts(value: object) -> None:
    server = MCPServer(
        endpoint="https://example.com/mcp", timeout=value, sse_read_timeout=value
    )
    restored = MCPServer.model_validate_json(server.model_dump_json())
    expected = (
        timedelta(milliseconds=1500)
        if isinstance(value, int)
        else timedelta(microseconds=1500)
    )
    assert restored.timeout == expected
    assert restored.sse_read_timeout == expected


@pytest.mark.parametrize("value", [0, "-1 ms", "1 ns", "invalid", None])
@pytest.mark.parametrize("name", ["timeout", "sse_read_timeout"])
def test_invalid_duration_timeout(name: str, value: object) -> None:
    with pytest.raises(ValueError, match=name):
        MCPServer(endpoint="https://example.com/mcp", **{name: value})


def test_default_retry_configuration() -> None:
    server = MCPServer(endpoint="https://example.com/mcp")
    assert server.max_retries == 3
    assert server.initial_backoff == timedelta(milliseconds=100)
    assert server.max_backoff == timedelta(seconds=10)


@pytest.mark.parametrize(
    ("initial_value", "max_value", "expected_initial", "expected_max"),
    [
        (
            timedelta(milliseconds=200),
            timedelta(seconds=5),
            timedelta(milliseconds=200),
            timedelta(seconds=5),
        ),
        ("200 ms", "5 s", timedelta(milliseconds=200), timedelta(seconds=5)),
        ("PT0.2S", "PT5S", timedelta(milliseconds=200), timedelta(seconds=5)),
        (200, 5000, timedelta(milliseconds=200), timedelta(seconds=5)),
        (0, 0, timedelta(0), timedelta(0)),
    ],
)
def test_retry_configuration_and_serialization(
    initial_value: object,
    max_value: object,
    expected_initial: timedelta,
    expected_max: timedelta,
) -> None:
    server = MCPServer(
        endpoint="https://example.com/mcp",
        max_retries=5,
        initial_backoff=initial_value,
        max_backoff=max_value,
    )
    restored = MCPServer.model_validate_json(server.model_dump_json())
    assert restored.max_retries == 5
    assert restored.initial_backoff == expected_initial
    assert restored.max_backoff == expected_max


@pytest.mark.parametrize("value", [-1, True, False, 1.5, "3"])
def test_invalid_max_retries(value: object) -> None:
    with pytest.raises(ValueError, match="max_retries"):
        MCPServer(endpoint="https://example.com/mcp", max_retries=value)


@pytest.mark.parametrize("value", ["-1 ms", "1 ns", "invalid", None])
@pytest.mark.parametrize("name", ["initial_backoff", "max_backoff"])
def test_invalid_backoff_duration(name: str, value: object) -> None:
    with pytest.raises(ValueError, match=name):
        MCPServer(endpoint="https://example.com/mcp", **{name: value})


def test_max_backoff_smaller_than_initial_backoff_rejected() -> None:
    with pytest.raises(ValueError, match="max_backoff"):
        MCPServer(
            endpoint="https://example.com/mcp",
            initial_backoff="500 ms",
            max_backoff="100 ms",
        )


def _http_status_error(status_code: int) -> httpx.HTTPStatusError:
    request = httpx.Request("POST", "https://example.com/mcp")
    response = httpx.Response(status_code, request=request)
    return httpx.HTTPStatusError(
        f"Server returned HTTP {status_code}", request=request, response=response
    )


def test_retry_succeeds_across_all_remote_operations() -> None:
    """Transient failures are retried for call_tool, list_tools, list_prompts, get_prompt."""
    attempts = {"call": 0, "list_tools": 0, "list_prompts": 0, "get_prompt": 0}
    sleep_calls: list[float] = []

    class FlakySession:
        def get_server_capabilities(self) -> ServerCapabilities:
            return ServerCapabilities(prompts={})

        async def call_tool(self, *args: object, **kwargs: object) -> CallToolResult:
            attempts["call"] += 1
            if attempts["call"] < 3:
                msg = "Connection refused"
                raise httpx.ConnectError(msg)
            return CallToolResult(
                content=[TextContent(type="text", text="ok")], isError=False
            )

        async def list_tools(self) -> ListToolsResult:
            attempts["list_tools"] += 1
            if attempts["list_tools"] == 1:
                raise _http_status_error(503)
            return ListToolsResult(
                tools=[
                    McpToolSchema(
                        name="add",
                        description="Add numbers",
                        inputSchema={"type": "object", "properties": {}},
                    )
                ]
            )

        async def list_prompts(self) -> ListPromptsResult:
            attempts["list_prompts"] += 1
            if attempts["list_prompts"] == 1:
                raise _http_status_error(429)
            return ListPromptsResult(
                prompts=[
                    McpPromptSchema(
                        name="greet",
                        description="Greeting prompt",
                        arguments=[],
                    )
                ]
            )

        async def get_prompt(
            self, name: str, arguments: object = None
        ) -> GetPromptResult:
            attempts["get_prompt"] += 1
            if attempts["get_prompt"] == 1:
                raise McpError(
                    ErrorData(
                        code=408,
                        message="Timed out while waiting for response to ClientRequest",
                    )
                )
            return GetPromptResult(
                messages=[
                    PromptMessage(
                        role="user",
                        content=TextContent(type="text", text="hello"),
                    )
                ]
            )

    @asynccontextmanager
    async def get_session(server: MCPServer) -> AsyncIterator[FlakySession]:
        yield FlakySession()

    async def fake_sleep(delay: float) -> None:
        sleep_calls.append(delay)

    server = MCPServer(
        endpoint="https://example.com/mcp",
        max_retries=3,
        initial_backoff="100 ms",
        max_backoff="1 s",
    )
    with (
        patch.object(MCPServer, "_get_session", get_session),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
    ):
        assert asyncio.run(server.call_tool_async("add")) == ["ok"]
        tools = server.list_tools()
        prompts = server.list_prompts()
        messages = server.get_prompt("greet")

    assert attempts == {"call": 3, "list_tools": 2, "list_prompts": 2, "get_prompt": 2}
    assert [t.name for t in tools] == ["add"]
    assert [p.name for p in prompts] == ["greet"]
    assert messages == [ChatMessage.of(MessageRole.USER, "hello")]
    assert len(sleep_calls) == 5


def test_retry_exponential_backoff_windows_and_exhaustion() -> None:
    """Backoff window doubles on each retry and caps at max_backoff."""
    attempts = 0
    uniform_bounds: list[tuple[float, float]] = []
    sleep_delays: list[float] = []

    @asynccontextmanager
    async def failing_session(server: MCPServer) -> AsyncIterator[object]:
        nonlocal attempts
        attempts += 1
        msg = "timed out"
        raise httpx.ReadTimeout(msg)
        yield  # pragma: no cover

    async def fake_sleep(delay: float) -> None:
        sleep_delays.append(delay)

    def fake_uniform(low: float, high: float) -> float:
        uniform_bounds.append((low, high))
        return high

    server = MCPServer(
        endpoint="https://example.com/mcp",
        max_retries=3,
        initial_backoff="100 ms",
        max_backoff="250 ms",
    )
    with (
        patch.object(MCPServer, "_get_session", failing_session),
        patch(
            "flink_agents.integrations.mcp.mcp.random.uniform", side_effect=fake_uniform
        ),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
        pytest.raises(httpx.ReadTimeout, match="timed out"),
    ):
        server.list_tools()

    assert attempts == 4
    assert uniform_bounds == [(0.0, 0.1), (0.0, 0.2), (0.0, 0.25)]
    assert sleep_delays == [0.1, 0.2, 0.25]


def test_retry_disabled_when_max_retries_is_zero() -> None:
    attempts = 0
    sleep_calls: list[float] = []

    @asynccontextmanager
    async def failing_session(server: MCPServer) -> AsyncIterator[object]:
        nonlocal attempts
        attempts += 1
        msg = "Connection refused"
        raise httpx.ConnectError(msg)
        yield  # pragma: no cover

    async def fake_sleep(delay: float) -> None:
        sleep_calls.append(delay)

    server = MCPServer(endpoint="https://example.com/mcp", max_retries=0)
    with (
        patch.object(MCPServer, "_get_session", failing_session),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
        pytest.raises(httpx.ConnectError),
    ):
        server.list_tools()

    assert attempts == 1
    assert sleep_calls == []


@pytest.mark.parametrize(
    "error",
    [
        _http_status_error(400),
        _http_status_error(401),
        _http_status_error(404),
        McpError(ErrorData(code=-32602, message="Invalid params")),
        ValueError("Invalid HTTP endpoint: ftp://example.com"),
    ],
    ids=["http-400", "http-401", "http-404", "mcp-invalid-params", "value-error"],
)
def test_non_retryable_errors_fail_immediately(error: Exception) -> None:
    attempts = 0
    sleep_calls: list[float] = []

    @asynccontextmanager
    async def failing_session(server: MCPServer) -> AsyncIterator[object]:
        nonlocal attempts
        attempts += 1
        raise error
        yield  # pragma: no cover

    async def fake_sleep(delay: float) -> None:
        sleep_calls.append(delay)

    server = MCPServer(endpoint="https://example.com/mcp", max_retries=3)
    with (
        patch.object(MCPServer, "_get_session", failing_session),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
        pytest.raises(type(error)),
    ):
        server.list_tools()

    assert attempts == 1
    assert sleep_calls == []


def test_protocol_tool_error_is_not_retried() -> None:
    attempts = 0
    sleep_calls: list[float] = []

    class ErrorResultSession:
        async def call_tool(self, *args: object, **kwargs: object) -> CallToolResult:
            nonlocal attempts
            attempts += 1
            return CallToolResult(
                content=[TextContent(type="text", text="business failure")],
                isError=True,
            )

    @asynccontextmanager
    async def get_session(server: MCPServer) -> AsyncIterator[ErrorResultSession]:
        yield ErrorResultSession()

    async def fake_sleep(delay: float) -> None:
        sleep_calls.append(delay)

    server = MCPServer(endpoint="https://example.com/mcp", max_retries=3)
    with (
        patch.object(MCPServer, "_get_session", get_session),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
        pytest.raises(RuntimeError, match="business failure"),
    ):
        asyncio.run(server.call_tool_async("lookup"))

    assert attempts == 1
    assert sleep_calls == []


def test_java_camel_case_retry_aliases() -> None:
    """Java-to-Python delegation passes camelCase retry arguments."""
    descriptor = ResourceDescriptor(
        clazz="flink_agents.integrations.mcp.mcp.MCPServer",
        endpoint="https://example.com/mcp",
        maxRetries=0,
        initialBackoff="200 ms",
        maxBackoff="PT5S",
    )
    provider = PythonResourceProvider(
        name="mcp",
        type=ResourceType.MCP_SERVER,
        descriptor=descriptor,
    )
    server = provider.provide(
        resource_context=Mock(spec=ResourceContext),
        config=AgentConfiguration(),
    )
    assert isinstance(server, MCPServer)
    assert server.max_retries == 0
    assert server.initial_backoff == timedelta(milliseconds=200)
    assert server.max_backoff == timedelta(seconds=5)

    attempts = 0
    sleep_calls: list[float] = []

    @asynccontextmanager
    async def failing_session(server: MCPServer) -> AsyncIterator[object]:
        nonlocal attempts
        attempts += 1
        msg = "Connection refused"
        raise httpx.ConnectError(msg)
        yield  # pragma: no cover

    async def fake_sleep(delay: float) -> None:
        sleep_calls.append(delay)

    with (
        patch.object(MCPServer, "_get_session", failing_session),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
        pytest.raises(httpx.ConnectError),
    ):
        server.list_tools()

    assert attempts == 1
    assert sleep_calls == []


def test_exception_group_retry_classification() -> None:
    """TaskGroup ExceptionGroups retry only when all sub-exceptions are retryable."""
    exc_group_cls = getattr(builtins, "ExceptionGroup", None)
    if exc_group_cls is None:
        from exceptiongroup import ExceptionGroup as BackportExceptionGroup

        exc_group_cls = BackportExceptionGroup

    attempts = 0

    class RecoveringSession:
        async def list_tools(self) -> ListToolsResult:
            return ListToolsResult(tools=[])

    @asynccontextmanager
    async def transient_group_session(
        server: MCPServer,
    ) -> AsyncIterator[RecoveringSession]:
        nonlocal attempts
        attempts += 1
        if attempts == 1:
            msg = "task group"
            raise exc_group_cls(msg, [_http_status_error(503)])
        yield RecoveringSession()

    async def fake_sleep(delay: float) -> None:
        return None

    server = MCPServer(endpoint="https://example.com/mcp", max_retries=2)
    with (
        patch.object(MCPServer, "_get_session", transient_group_session),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
    ):
        assert server.list_tools() == []
    assert attempts == 2

    mixed_attempts = 0

    @asynccontextmanager
    async def mixed_group_session(server: MCPServer) -> AsyncIterator[object]:
        nonlocal mixed_attempts
        mixed_attempts += 1
        msg = "task group"
        raise exc_group_cls(
            msg,
            [_http_status_error(503), _http_status_error(400)],
        )
        yield  # pragma: no cover

    with (
        patch.object(MCPServer, "_get_session", mixed_group_session),
        patch(
            "flink_agents.integrations.mcp.mcp.asyncio.sleep", side_effect=fake_sleep
        ),
        pytest.raises(exc_group_cls),
    ):
        server.list_tools()
    assert mixed_attempts == 1
