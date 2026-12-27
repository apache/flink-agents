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
import base64
import builtins
import json
import pickle
import runpy
import socket
import time
import warnings
from contextlib import asynccontextmanager, nullcontext
from datetime import timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from typing import Any, AsyncIterator, ClassVar, Dict, Iterator, List
from unittest.mock import Mock, call, patch
from urllib.parse import parse_qs, urlparse

import anyio
import httpx
import pytest
import uvicorn
from mcp.client.auth import OAuthClientProvider, TokenStorage
from mcp.client.session import ClientSession
from mcp.client.streamable_http import streamable_http_client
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
    PaginatedRequestParams,
    PromptArgument,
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

from flink_agents.api.agents.agent import Agent
from flink_agents.api.chat_message import (
    ChatMessage,
    ImageBlock,
    MessageRole,
    TextBlock,
)
from flink_agents.api.resource import ResourceDescriptor, ResourceName, ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.tools import ToolResponse
from flink_agents.api.tools.tool import ToolMetadata
from flink_agents.api.trace import ToolExecutionMetadataKeys
from flink_agents.api.yaml.loader import build_agents
from flink_agents.integrations.mcp.auth import (
    ApiKeyAuth,
    BasicAuth,
    BearerTokenAuth,
    CustomAuth,
    MCPAuth,
)
from flink_agents.integrations.mcp.mcp import (
    _EXCEPTION_GROUP_TYPES,
    MCPPrompt,
    MCPServer,
    MCPTool,
)
from flink_agents.plan.actions.tool_result_utils import to_tool_response
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.resource_provider import PythonResourceProvider
from flink_agents.runtime.mcp_resource_discovery import discover_mcp_resources
from flink_agents.runtime.resource_cache import ResourceCache


@pytest.fixture
def mcp_endpoint() -> Iterator[str]:
    """Keep the ephemeral port reserved from bind through server shutdown."""
    # FastMCP's session manager can only run once. Create a fresh server per test.
    mcp = runpy.run_path(str(Path(__file__).with_name("mcp_server.py")))["mcp"]
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
        server = uvicorn.Server(
            uvicorn.Config(mcp.streamable_http_app(), log_config=None)
        )
        thread = Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
        thread.start()
        try:
            deadline = time.monotonic() + 10
            while not server.started:
                if not thread.is_alive() or time.monotonic() >= deadline:
                    pytest.fail("MCP test server failed to start")
                time.sleep(0.01)
            yield f"http://127.0.0.1:{port}/mcp"
        finally:
            server.should_exit = True
            thread.join(timeout=5)
            assert not thread.is_alive()


def test_mcp(mcp_endpoint: str) -> None:
    mcp_server = MCPServer(endpoint=mcp_endpoint)
    prompts = mcp_server.list_prompts()
    assert len(prompts) == 1
    prompt = prompts[0]
    assert prompt.name == "ask_sum"
    message = prompt.format_messages(
        role=MessageRole.SYSTEM, variables={"a": "1", "b": "2"}
    )
    assert [
        ChatMessage.of(
            MessageRole.USER,
            "Can you please calculate the sum of 1 and 2?",
        )
    ] == message
    tools = mcp_server.list_tools()
    assert len(tools) == 2
    tool = tools[0]
    assert tool.name == "add"
    tool = next(t for t in tools if t.name == "image_with_caption")
    response = tool.call()
    assert not response.is_error()
    assert response.blocks == (
        TextBlock(text="Before the image."),
        ImageBlock.from_base64("image/png", "iVBORw0KGgo="),
        TextBlock(text="After the image."),
    )


@pytest.mark.parametrize("method", ["format_messages", "format_string"])
@pytest.mark.parametrize("required", [False, None])
@pytest.mark.parametrize("language", ["French", "", None])
def test_mcp_prompt_optional_arguments(
    method: str, required: bool | None, language: str | None
) -> None:
    prompt = MCPPrompt(
        name="translate",
        title=None,
        prompt_arguments=[
            PromptArgument(name="text", required=True),
            PromptArgument(name="language", required=required),
        ],
        mcp_server=MCPServer(endpoint="http://localhost:8000/mcp"),
    )
    arguments = {"text": "Hello"}
    if language is not None:
        arguments["language"] = language
    messages = [ChatMessage.of(MessageRole.USER, "Translated text")]

    with patch.object(MCPServer, "get_prompt", return_value=messages) as get_prompt:
        variables = {**arguments, "undeclared": "ignored"}
        if method == "format_messages":
            result = prompt.format_messages(variables=variables)
        else:
            result = prompt.format_string(**variables)

    get_prompt.assert_called_once_with("translate", arguments)
    assert result == (messages if method == "format_messages" else "Translated text")


def test_list_prompts_accepts_a_prompt_without_arguments() -> None:
    """The MCP schema lets a prompt omit ``arguments``; Java reads that as none."""

    class Session:
        def get_server_capabilities(self) -> ServerCapabilities:
            return ServerCapabilities(prompts={})

        async def list_prompts(self) -> ListPromptsResult:
            return ListPromptsResult(prompts=[McpPromptSchema(name="greet")])

    @asynccontextmanager
    async def get_session(server: MCPServer) -> AsyncIterator[Session]:
        yield Session()

    server = MCPServer(endpoint="http://localhost:8000/mcp")
    messages = [ChatMessage.of(MessageRole.USER, "Hello")]
    with (
        patch.object(MCPServer, "_get_session", get_session),
        patch.object(MCPServer, "get_prompt", return_value=messages) as get_prompt,
    ):
        (prompt,) = server.list_prompts()
        result = prompt.format_messages(variables={"undeclared": "ignored"})

    assert prompt.name == "greet"
    assert prompt.prompt_arguments == []
    get_prompt.assert_called_once_with("greet", {})
    assert result == messages


@pytest.mark.parametrize("method", ["format_messages", "format_string"])
def test_mcp_prompt_missing_required_argument(method: str) -> None:
    arguments = (
        {"variables": {"language": "French"}}
        if method == "format_messages"
        else {"language": "French"}
    )
    prompt = MCPPrompt(
        name="translate",
        title=None,
        prompt_arguments=[
            PromptArgument(name="text", required=True),
            PromptArgument(name="language", required=False),
        ],
        mcp_server=MCPServer(endpoint="http://localhost:8000/mcp"),
    )
    with (
        patch.object(MCPServer, "get_prompt") as get_prompt,
        pytest.raises(RuntimeError, match="Missing required argument text"),
    ):
        getattr(prompt, method)(**arguments)

    get_prompt.assert_not_called()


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


def make_oauth_provider(
    server_url: str, client_name: str, redirect_uri: str
) -> OAuthClientProvider:
    """A ``CustomAuth`` factory: callbacks and storage live in code, not config."""
    return OAuthClientProvider(
        server_url=server_url,
        client_metadata=OAuthClientMetadata(
            client_name=client_name,
            redirect_uris=[AnyUrl(redirect_uri)],
            grant_types=["authorization_code", "refresh_token"],
            response_types=["code"],
            scope="user",
        ),
        storage=InMemoryTokenStorage(),
        redirect_handler=handle_redirect,
        callback_handler=handle_callback,
    )


_factory_calls: List[Dict[str, Any]] = []


class _StaticHeaderAuth(httpx.Auth):
    def __init__(self, name: str, value: str) -> None:
        self.name = name
        self.value = value

    def auth_flow(self, request: httpx.Request) -> Iterator[httpx.Request]:
        request.headers[self.name] = self.value
        yield request


def make_header_auth(name: str, value: str) -> httpx.Auth:
    _factory_calls.append({"name": name, "value": value})
    return _StaticHeaderAuth(name, value)


def make_not_an_auth() -> str:
    return "not an auth"


_TEST_MODULE = "flink_agents.integrations.mcp.tests.test_mcp"


@pytest.mark.parametrize(
    ("auth", "expected_json"),
    [
        (
            BasicAuth(username="user", password="secret"),
            {"authType": "basic", "username": "user", "password": "secret"},
        ),
        (
            BearerTokenAuth(token="tok"),
            {"authType": "bearer", "token": "tok"},
        ),
        (
            ApiKeyAuth(header_name="X-API-Key", api_key="key"),
            {"authType": "api_key", "headerName": "X-API-Key", "apiKey": "key"},
        ),
        (
            CustomAuth(factory=f"{_TEST_MODULE}:make_header_auth", arguments={"a": 1}),
            {
                "authType": "custom",
                "factory": f"{_TEST_MODULE}:make_header_auth",
                "arguments": {"a": 1},
            },
        ),
    ],
    ids=["basic", "bearer", "api_key", "custom"],
)
def test_auth_serializes_as_plain_json(
    auth: MCPAuth, expected_json: Dict[str, Any]
) -> None:
    # The first three use the JSON shape of the Java classes of the same names.
    server = MCPServer(endpoint="https://example.com/mcp", auth=auth)

    data = server.model_dump_json()

    assert json.loads(data)["auth"] == expected_json
    assert MCPServer.model_validate_json(data).auth == auth
    assert (
        MCPServer.model_validate({"endpoint": "http://x", "auth": expected_json}).auth
        == auth
    )


@pytest.mark.parametrize(
    "auth",
    [
        BasicAuth(username="user", password="secret"),
        BearerTokenAuth(token="secret"),
        ApiKeyAuth(header_name="X-API-Key", api_key="secret"),
        CustomAuth(
            factory=f"{_TEST_MODULE}:make_header_auth",
            arguments={"name": "X-Key", "value": "secret"},
        ),
    ],
    ids=["basic", "bearer", "api_key", "custom"],
)
def test_auth_repr_hides_the_secret(auth: MCPAuth) -> None:
    assert "secret" not in repr(auth)
    assert "secret" not in repr(MCPServer(endpoint="http://x", auth=auth))


def test_auth_from_yaml_reaches_the_server_through_the_plan(tmp_path: Path) -> None:
    source = tmp_path / "mcp.yaml"
    source.write_text(f"""agents:
  - name: a
    mcp_servers:
      - name: basic
        clazz: mcp
        endpoint: http://basic.invalid/mcp
        headers: {{X-Trace: "1"}}
        timeout: 1500
        sse_read_timeout: 2 min
        max_retries: "7"
        initial_backoff: 0
        max_backoff: 0
        auth:
          authType: basic
          username: user
          password: secret
      - name: bearer
        clazz: mcp
        endpoint: http://bearer.invalid/mcp
        auth: {{authType: bearer, token: tok}}
      - name: api_key
        clazz: mcp
        endpoint: http://api-key.invalid/mcp
        auth: {{authType: api_key, headerName: X-API-Key, apiKey: key}}
      - name: custom
        clazz: mcp
        endpoint: http://custom.invalid/mcp
        auth:
          authType: custom
          factory: {_TEST_MODULE}:make_header_auth
          arguments: {{name: X-Custom, value: v}}
""")
    agents, _, _ = build_agents(source)
    config = AgentConfiguration()
    plan = AgentPlan.from_agent(agents["a"], config)
    restored = AgentPlan.model_validate_json(plan.model_dump_json())
    cache = ResourceCache(restored.resource_providers, config)

    server = cache.get_resource("basic", ResourceType.MCP_SERVER)
    assert server.headers == {"X-Trace": "1"}
    assert server.timeout == timedelta(milliseconds=1500)
    assert server.sse_read_timeout == timedelta(minutes=2)
    assert server.max_retries == 7
    assert server.initial_backoff == server.max_backoff == timedelta(0)

    def auth_of(name: str) -> MCPAuth | None:
        return cache.get_resource(name, ResourceType.MCP_SERVER).auth

    assert auth_of("basic") == BasicAuth(username="user", password="secret")
    assert auth_of("bearer") == BearerTokenAuth(token="tok")
    assert auth_of("api_key") == ApiKeyAuth(header_name="X-API-Key", api_key="key")
    assert auth_of("custom") == CustomAuth(
        factory=f"{_TEST_MODULE}:make_header_auth",
        arguments={"name": "X-Custom", "value": "v"},
    )
    cache.close()


def test_auth_declared_in_a_descriptor_reaches_the_server_through_the_plan() -> None:
    agent = Agent()
    agent.add_resource(
        "remote",
        ResourceType.MCP_SERVER,
        ResourceDescriptor(
            clazz=ResourceName.MCP_SERVER,
            endpoint="http://remote.invalid/mcp",
            auth=BearerTokenAuth(token="tok"),
        ),
    )
    config = AgentConfiguration()
    plan_json = AgentPlan.from_agent(agent, config).model_dump_json()
    restored = AgentPlan.model_validate_json(plan_json)
    cache = ResourceCache(restored.resource_providers, config)

    assert '"authType":"bearer"' in plan_json
    server = cache.get_resource("remote", ResourceType.MCP_SERVER)
    assert server.auth == BearerTokenAuth(token="tok")
    cache.close()


_unpickled: List[str] = []


def _record_unpickling() -> str:
    _unpickled.append("called")
    return "unpickled"


class _UnpicklingProbe:
    def __reduce__(self) -> tuple:
        return (_record_unpickling, ())


def test_string_auth_is_rejected_and_never_unpickled() -> None:
    _unpickled.clear()
    payload = base64.b64encode(pickle.dumps(_UnpicklingProbe())).decode()

    with pytest.raises(TypeError, match="not a string"):
        MCPServer(endpoint="http://x", auth=payload)
    with pytest.raises(TypeError, match="not a string") as raised:
        MCPServer.model_validate_json(
            json.dumps({"endpoint": "http://x", "auth": payload})
        )
    assert _unpickled == []
    assert payload not in str(raised.value)


def test_string_auth_in_a_descriptor_fails_when_the_server_is_built() -> None:
    # The plan builds, because descriptor arguments are only data; the server
    # rejects the value when the operator starts.
    agent = Agent()
    agent.add_resource(
        "remote",
        ResourceType.MCP_SERVER,
        ResourceDescriptor(
            clazz=ResourceName.MCP_SERVER,
            endpoint="http://remote.invalid/mcp",
            auth="Bearer s3cret-token",
        ),
    )
    config = AgentConfiguration()
    plan_json = AgentPlan.from_agent(agent, config).model_dump_json()
    cache = ResourceCache(
        AgentPlan.model_validate_json(plan_json).resource_providers, config
    )

    with pytest.raises(TypeError, match="not a string") as raised:
        cache.get_resource("remote", ResourceType.MCP_SERVER)
    # The value may be a credential, so the error must not repeat it.
    assert "s3cret-token" not in str(raised.value)


def test_httpx_auth_instance_is_rejected() -> None:
    with pytest.raises(TypeError, match="not an httpx.Auth instance"):
        MCPServer(endpoint="http://x", auth=httpx.BasicAuth("user", "secret"))


@pytest.mark.parametrize(
    ("auth", "match"),
    [
        (
            {"authType": "oauth", "token": "t"},
            "does not match any of the expected tags",
        ),
        ({"token": "t"}, "Unable to extract tag"),
        ({"authType": "bearer"}, "token"),
        (
            {"authType": "bearer", "token": "t", "extra": 1},
            "Extra inputs are not permitted",
        ),
        ({"authType": "custom", "factory": "no_colon"}, "<module>:<qualname>"),
        ({"authType": "custom", "factory": "pkg:"}, "<module>:<qualname>"),
        ({"authType": "custom", "factory": " os : getcwd"}, "<module>:<qualname>"),
        ({"authType": "custom", "factory": ".rel:make"}, "<module>:<qualname>"),
        (
            {"authType": "custom", "factory": "pkg:make", "arguments": {"a": {1, 2}}},
            "arguments",
        ),
    ],
    ids=[
        "unknown-type",
        "no-type",
        "missing-field",
        "extra-field",
        "factory-no-colon",
        "factory-no-name",
        "factory-spaces",
        "factory-relative",
        "arguments-not-json",
    ],
)
def test_invalid_auth_config_is_rejected(auth: Dict[str, Any], match: str) -> None:
    with pytest.raises(ValueError, match=match):
        MCPServer(endpoint="http://x", auth=auth)


def test_custom_auth_builds_an_oauth_provider_from_json() -> None:
    server = MCPServer(
        endpoint="http://localhost:8080",
        auth=CustomAuth(
            factory=f"{_TEST_MODULE}:make_oauth_provider",
            arguments={
                "server_url": "http://localhost:8001",
                "client_name": "Example MCP Client",
                "redirect_uri": "http://localhost:3000/callback",
            },
        ),
    )
    restored = MCPServer.model_validate_json(server.model_dump_json())

    provider = restored._get_httpx_auth()

    assert isinstance(provider, OAuthClientProvider)
    # Built once per server, so the provider and its tokens are shared by every
    # connection of that server.
    assert restored._get_httpx_auth() is provider


@pytest.mark.parametrize(
    ("factory", "error", "match"),
    [
        (
            f"{_TEST_MODULE}:make_not_an_auth",
            TypeError,
            "returned str, expected an httpx.Auth",
        ),
        (f"{_TEST_MODULE}:missing_factory", AttributeError, "missing_factory"),
        (
            "flink_agents_no_such_module:make",
            ModuleNotFoundError,
            "flink_agents_no_such_module",
        ),
    ],
    ids=["wrong-return-type", "missing-attribute", "missing-module"],
)
def test_custom_auth_factory_errors_surface_on_connect(
    factory: str, error: type, match: str
) -> None:
    server = MCPServer(
        endpoint="http://127.0.0.1:9/mcp", auth=CustomAuth(factory=factory)
    )

    with pytest.raises(error, match=match):
        server.list_tools()


def test_custom_auth_factory_error_fails_startup_naming_the_server() -> None:
    agent = Agent()
    agent.add_resource(
        "remote",
        ResourceType.MCP_SERVER,
        ResourceDescriptor(
            clazz=ResourceName.MCP_SERVER,
            endpoint="http://127.0.0.1:9/mcp",
            auth=CustomAuth(factory=f"{_TEST_MODULE}:make_not_an_auth"),
        ),
    )
    config = AgentConfiguration()
    cache = ResourceCache(
        AgentPlan.from_agent(agent, config).resource_providers, config
    )

    with pytest.raises(RuntimeError, match="MCP server 'remote'") as raised:
        discover_mcp_resources(cache)
    assert isinstance(raised.value.__cause__, TypeError)
    cache.close()


class _RecordingMCPHandler(BaseHTTPRequestHandler):
    """Answers ``initialize`` and ``tools/list`` on ``/mcp`` and records requests.

    ``/old`` redirects to ``/mcp`` with a 307.
    """

    requests: ClassVar[List[Dict[str, Any]]] = []

    def log_message(self, format: str, *args: Any) -> None:
        pass

    def do_POST(self) -> None:
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
        type(self).requests.append(
            {
                "path": self.path,
                "method": body.get("method"),
                "headers": httpx.Headers(self.headers.items()),
            }
        )
        if self.path == "/old":
            self.send_response(307)
            self.send_header("Location", "/mcp")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if "id" not in body:
            self.send_response(202)
            self.end_headers()
            return
        if body["method"] == "initialize":
            result = {
                "protocolVersion": body["params"]["protocolVersion"],
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "recording", "version": "1"},
            }
        else:
            result = {"tools": []}
        data = json.dumps({"jsonrpc": "2.0", "id": body["id"], "result": result})
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data.encode())

    def do_GET(self) -> None:
        self.send_response(405)
        self.end_headers()


@pytest.fixture
def recording_server() -> Iterator[str]:
    _RecordingMCPHandler.requests = []
    server = ThreadingHTTPServer(("127.0.0.1", 0), _RecordingMCPHandler)
    thread = Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_port}"
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


@pytest.mark.parametrize(
    ("auth", "header", "value"),
    [
        (
            BasicAuth(username="user", password="secret"),
            "Authorization",
            "Basic " + base64.b64encode(b"user:secret").decode(),
        ),
        (
            BasicAuth(username="\u00fcser", password="p\u00e4ss"),
            "Authorization",
            "Basic " + base64.b64encode("\u00fcser:p\u00e4ss".encode()).decode(),
        ),
        (BearerTokenAuth(token="tok"), "Authorization", "Bearer tok"),
        (ApiKeyAuth(header_name="X-API-Key", api_key="key"), "X-API-Key", "key"),
    ],
    ids=["basic", "basic-utf8", "bearer", "api_key"],
)
def test_auth_and_headers_are_sent_on_every_request(
    recording_server: str, auth: MCPAuth, header: str, value: str
) -> None:
    server = MCPServer(
        endpoint=f"{recording_server}/mcp",
        headers={"X-Trace": "1", header.lower(): "stale"},
        auth=auth,
    )

    assert server.list_tools() == []

    requests = _RecordingMCPHandler.requests
    assert {"initialize", "tools/list"} <= {request["method"] for request in requests}
    for request in requests:
        assert request["headers"][header] == value
        assert request["headers"]["X-Trace"] == "1"


def test_without_auth_only_the_configured_headers_are_sent(
    recording_server: str,
) -> None:
    server = MCPServer(endpoint=f"{recording_server}/mcp", headers={"X-Trace": "1"})

    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        assert server.list_tools() == []

    assert not [w for w in caught if issubclass(w.category, DeprecationWarning)]
    requests = _RecordingMCPHandler.requests
    assert {"initialize", "tools/list"} <= {request["method"] for request in requests}
    for request in requests:
        assert request["headers"]["X-Trace"] == "1"
        assert "Authorization" not in request["headers"]


@pytest.mark.parametrize(
    ("options", "request_seconds", "read_seconds"),
    [
        ({}, 30, 300),
        ({"timeout": "5 s", "sse_read_timeout": "7000"}, 5, 7),
    ],
)
def test_each_connection_uses_a_client_with_the_configured_timeouts_and_closes_it(
    recording_server: str, options: dict, request_seconds: int, read_seconds: int
) -> None:
    clients: List[httpx.AsyncClient] = []

    def recording_transport(url: str, *, http_client: httpx.AsyncClient) -> Any:
        clients.append(http_client)
        return streamable_http_client(url, http_client=http_client)

    server = MCPServer(endpoint=f"{recording_server}/mcp", **options)
    with (
        patch(
            "flink_agents.integrations.mcp.mcp.streamable_http_client",
            recording_transport,
        ),
        patch(
            "flink_agents.integrations.mcp.mcp.ClientSession", wraps=ClientSession
        ) as sessions,
        patch.object(
            ClientSession, "call_tool", return_value=CallToolResult(content=[])
        ) as call,
    ):
        server.list_tools()
        asyncio.run(server.call_tool_async("lookup"))

    timeout = timedelta(seconds=request_seconds)
    assert sessions.call_count == 2
    for invocation in sessions.call_args_list:
        assert invocation.kwargs["read_timeout_seconds"] == timeout
    assert call.call_args.kwargs["read_timeout_seconds"] == timeout
    assert len(clients) == 2
    for client in clients:
        assert client.timeout == httpx.Timeout(request_seconds, read=read_seconds)
        assert client.is_closed


def test_auth_replaces_a_header_with_the_same_name(recording_server: str) -> None:
    server = MCPServer(
        endpoint=f"{recording_server}/mcp",
        headers={"Authorization": "Bearer stale"},
        auth=BearerTokenAuth(token="tok"),
    )

    server.list_tools()

    for request in _RecordingMCPHandler.requests:
        assert request["headers"]["Authorization"] == "Bearer tok"


def test_same_origin_redirect_is_followed_with_auth(recording_server: str) -> None:
    server = MCPServer(
        endpoint=f"{recording_server}/old", auth=BearerTokenAuth(token="tok")
    )

    assert server.list_tools() == []

    requests = _RecordingMCPHandler.requests
    assert {"initialize", "tools/list"} <= {
        request["method"] for request in requests if request["path"] == "/mcp"
    }
    for request in requests:
        assert request["headers"]["Authorization"] == "Bearer tok"


def test_custom_auth_is_built_once_and_used_by_every_connection(
    recording_server: str,
) -> None:
    _factory_calls.clear()
    server = MCPServer(
        endpoint=f"{recording_server}/mcp",
        auth=CustomAuth(
            factory=f"{_TEST_MODULE}:make_header_auth",
            arguments={"name": "X-Custom", "value": "v"},
        ),
    )

    server.list_tools()
    server.list_tools()

    assert _factory_calls == [{"name": "X-Custom", "value": "v"}]
    requests = _RecordingMCPHandler.requests
    assert [r["method"] for r in requests].count("initialize") == 2
    assert all(request["headers"]["X-Custom"] == "v" for request in requests)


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


def _lookup_tool(endpoint: str) -> MCPTool:
    return MCPTool(
        metadata=ToolMetadata(
            name="lookup",
            description="Lookup a value.",
            args_schema={"type": "object", "properties": {}},
        ),
        mcp_server=MCPServer(endpoint=endpoint, max_retries=0),
    )


def test_error_reported_by_a_real_server_reaches_the_model(mcp_endpoint: str) -> None:
    # The test server has no such tool, which it reports as an error result.
    response = _lookup_tool(mcp_endpoint).call()

    assert response == ToolResponse.error(
        "Error calling MCP tool 'lookup': "
        "MCP tool 'lookup' returned an error: Unknown tool: lookup"
    )


def test_connection_failure_hides_the_reason_from_the_model() -> None:
    # Not every platform refuses a connection to a closed port promptly, so the refusal
    # is simulated below the MCP client.
    with patch(
        "anyio.connect_tcp", side_effect=ConnectionRefusedError("connection refused")
    ) as connect:
        response = _lookup_tool("http://127.0.0.1:1/mcp").call()

    connect.assert_called()
    assert response == ToolResponse(
        blocks=[TextBlock(text="Error calling MCP tool 'lookup'.")],
        error_message="connection refused",
    )


@pytest.mark.parametrize(
    ("failure", "reason"),
    [
        (McpError(ErrorData(code=-32602, message="bad cursor")), "bad cursor"),
        (RuntimeError("session lost"), "session lost"),
        (TimeoutError(), "TimeoutError"),
        (
            _EXCEPTION_GROUP_TYPES[0](
                "unhandled errors",
                [
                    ValueError("first"),
                    _EXCEPTION_GROUP_TYPES[0]("nested", [OSError("second")]),
                ],
            ),
            "first; second",
        ),
    ],
    ids=["protocol", "runtime", "no-message", "nested-group"],
)
def test_other_failures_hide_the_reason_from_the_model(
    failure: Exception, reason: str
) -> None:
    @asynccontextmanager
    async def get_session(server: MCPServer) -> AsyncIterator[Mock]:
        yield Mock(call_tool=Mock(side_effect=failure))

    with patch.object(MCPServer, "_get_session", get_session):
        response = _lookup_tool("http://localhost/mcp").call()

    assert response == ToolResponse(
        blocks=[TextBlock(text="Error calling MCP tool 'lookup'.")],
        error_message=reason,
    )


def test_mcp_tool_success_returns_text_blocks() -> None:
    tool = MCPTool(
        metadata=ToolMetadata(
            name="lookup",
            description="Lookup a value.",
            args_schema={"type": "object", "properties": {}},
        ),
        mcp_server=_ProtocolSuccessServer(endpoint="http://localhost/mcp"),
    )

    assert tool.call(query="flink") == ToolResponse.text("result")


@pytest.mark.parametrize(
    "content_item",
    [
        EmbeddedResource(
            type="resource",
            resource=TextResourceContents(uri="file:///report.txt", text="report"),
        ),
        EmbeddedResource(
            type="resource",
            resource=BlobResourceContents(
                uri="file:///report.bin",
                mimeType="application/octet-stream",
                blob="/wA=",
            ),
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
    assert len(response.blocks) == 1
    block = response.blocks[0]
    if isinstance(content_item, ResourceLink):
        assert json.loads(block.text) == content_item.model_dump(mode="json")
    elif isinstance(content_item.resource, TextResourceContents):
        assert block.text == content_item.resource.text
    else:
        assert block.type == "document"
        assert block.media_type == content_item.resource.mimeType
        assert block.source.data == content_item.resource.blob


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


@pytest.mark.parametrize(
    "value", [-1, True, False, 1.5, 1.0, "3.0", None, 2**31 - 1, 2**31]
)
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


def test_list_tools_and_prompts_follow_cursors() -> None:
    session = Mock(spec=ClientSession)
    session.get_server_capabilities.return_value = ServerCapabilities(prompts={})
    first = ListToolsResult(
        tools=[McpToolSchema(name="first", inputSchema={})], nextCursor="tools/2"
    )
    last = ListToolsResult(tools=[McpToolSchema(name="last", inputSchema={})])
    session.list_tools.side_effect = [first, last, first, last]
    session.list_prompts.side_effect = [
        ListPromptsResult(prompts=[], nextCursor="prompts/2"),
        ListPromptsResult(prompts=[McpPromptSchema(name="greet", arguments=[])]),
    ]
    server = MCPServer(endpoint="https://example.com/mcp")
    with patch.object(MCPServer, "_get_session", return_value=nullcontext(session)):
        assert [tool.name for tool in server.list_tools()] == ["first", "last"]
        assert server.get_tool("last").name == "last"
        assert [prompt.name for prompt in server.list_prompts()] == ["greet"]
    tool_pages = [call(), call(params=PaginatedRequestParams(cursor="tools/2"))]
    assert session.list_tools.await_args_list == tool_pages * 2
    assert session.list_prompts.await_args_list == [
        call(),
        call(params=PaginatedRequestParams(cursor="prompts/2")),
    ]


def test_list_tools_restarts_after_a_transient_page_failure() -> None:
    first = Mock(spec=ClientSession)
    first.list_tools.side_effect = [
        ListToolsResult(
            tools=[McpToolSchema(name="stale", inputSchema={})], nextCursor="next"
        ),
        _http_status_error(503),
    ]
    second = Mock(spec=ClientSession)
    second.list_tools.return_value = ListToolsResult(
        tools=[McpToolSchema(name="fresh", inputSchema={})]
    )
    server = MCPServer(endpoint="https://example.com/mcp", max_retries=1)
    with (
        patch.object(
            MCPServer,
            "_get_session",
            side_effect=[nullcontext(first), nullcontext(second)],
        ),
        patch("flink_agents.integrations.mcp.mcp.asyncio.sleep"),
    ):
        assert [tool.name for tool in server.list_tools()] == ["fresh"]
    second.list_tools.assert_awaited_once_with()


def test_list_prompts_rejects_a_cursor_cycle() -> None:
    session = Mock(spec=ClientSession)
    session.get_server_capabilities.return_value = ServerCapabilities(prompts={})
    session.list_prompts.side_effect = [
        ListPromptsResult(prompts=[], nextCursor=cursor) for cursor in ("a", "b", "a")
    ]
    server = MCPServer(endpoint="https://example.com/mcp")
    with (
        patch.object(MCPServer, "_get_session", return_value=nullcontext(session)),
        pytest.raises(RuntimeError, match="repeated pagination cursor"),
    ):
        server.list_prompts()


def test_list_prompts_without_capability_skips_request() -> None:
    session = Mock(spec=ClientSession)
    session.get_server_capabilities.return_value = ServerCapabilities()
    server = MCPServer(endpoint="https://example.com/mcp")
    with patch.object(MCPServer, "_get_session", return_value=nullcontext(session)):
        assert server.list_prompts() == []
    session.list_prompts.assert_not_awaited()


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
        assert asyncio.run(server.call_tool_async("add")) == [TextBlock(text="ok")]
        tools = server.list_tools()
        prompts = server.list_prompts()
        messages = server.get_prompt("greet")

    assert attempts == {"call": 3, "list_tools": 2, "list_prompts": 2, "get_prompt": 2}
    assert [t.name for t in tools] == ["add"]
    assert [p.name for p in prompts] == ["greet"]
    assert messages == [ChatMessage.of(MessageRole.USER, "hello")]
    assert len(sleep_calls) == 5


@pytest.mark.parametrize(
    ("options", "retries"), [({}, 3), ({"max_retries": "7"}, 7)]
)
def test_retry_exponential_backoff_windows_and_exhaustion(
    options: dict, retries: int
) -> None:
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
        max_backoff="250 ms",
        **options,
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

    assert attempts == retries + 1
    windows = [0.1, 0.2] + [0.25] * (retries - 2)
    assert uniform_bounds == [(0.0, delay) for delay in windows]
    assert sleep_delays == windows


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
