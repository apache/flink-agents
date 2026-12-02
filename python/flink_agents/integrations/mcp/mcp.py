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
import logging
import random
from abc import ABC
from collections.abc import Awaitable, Callable
from contextlib import AsyncExitStack, asynccontextmanager
from datetime import timedelta
from typing import Any, AsyncIterator, Dict, List, Mapping, TypeVar
from urllib.parse import urlparse

import httpx
from mcp.client.session import ClientSession
from mcp.client.streamable_http import streamable_http_client
from mcp.shared.exceptions import McpError
from mcp.types import PromptArgument, TextContent
from pydantic import (
    AliasChoices,
    ConfigDict,
    Field,
    PrivateAttr,
    field_validator,
    model_validator,
)
from typing_extensions import override

from flink_agents.api.chat_message import ChatMessage, DataContentBlock, MessageRole
from flink_agents.api.duration import parse_duration
from flink_agents.api.prompts.prompt import Prompt
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.tools import ToolExecutionMetadataProvider, ToolResponse
from flink_agents.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agents.api.trace import (
    ToolExecutionMetadataKeys,
)
from flink_agents.integrations.mcp.auth import AnyMCPAuth, MCPAuth
from flink_agents.integrations.mcp.utils import to_content_block

try:
    from exceptiongroup import BaseExceptionGroup as _BackportBaseExceptionGroup
except ImportError:  # pragma: no cover
    _BackportBaseExceptionGroup = None

logger = logging.getLogger(__name__)

_T = TypeVar("_T")

DEFAULT_MAX_RETRIES = 3
DEFAULT_INITIAL_BACKOFF = timedelta(milliseconds=100)
DEFAULT_MAX_BACKOFF = timedelta(seconds=10)

_RETRYABLE_HTTP_STATUS_CODES = frozenset({429, 503})
_EXCEPTION_GROUP_TYPES: tuple[type[BaseException], ...] = tuple(
    cls
    for cls in (
        getattr(builtins, "BaseExceptionGroup", None),
        _BackportBaseExceptionGroup,
    )
    if cls is not None
)


def _is_retryable_mcp_exception(
    exc: BaseException,
    _visited: set[int] | None = None,
) -> bool:
    """Return whether an MCP call exception represents a transient failure."""
    if _visited is None:
        _visited = set()
    exc_id = id(exc)
    if exc_id in _visited:
        return False
    _visited.add(exc_id)

    if _EXCEPTION_GROUP_TYPES and isinstance(exc, _EXCEPTION_GROUP_TYPES):
        sub_exceptions = exc.exceptions
        return bool(sub_exceptions) and all(
            _is_retryable_mcp_exception(sub, _visited) for sub in sub_exceptions
        )

    if isinstance(
        exc,
        TimeoutError
        | ConnectionError
        | httpx.TimeoutException
        | httpx.NetworkError
        | httpx.RemoteProtocolError,
    ):
        return True

    if isinstance(exc, httpx.HTTPStatusError):
        return (
            exc.response is not None
            and exc.response.status_code in _RETRYABLE_HTTP_STATUS_CODES
        )

    if isinstance(exc, McpError):
        return exc.error.code == httpx.codes.REQUEST_TIMEOUT

    for chained in (exc.__cause__, exc.__context__):
        if chained is not None and _is_retryable_mcp_exception(chained, _visited):
            return True

    return False


class MCPTool(Tool, ToolExecutionMetadataProvider):
    """MCP tool definition that can be called directly.

    This represents a single tool from an MCP server.
    """

    mcp_server: "MCPServer" = Field(default=None)
    mcp_server_name: str | None = None

    @classmethod
    @override
    def tool_type(cls) -> ToolType:
        return ToolType.MCP

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        """Call the MCP tool with the given arguments."""
        if self.mcp_server is None:
            return ToolResponse.error(
                "MCP tool call requires a reference to the MCP server",
                tool_name=self.metadata.name,
            )

        try:
            blocks = asyncio.run(
                self.mcp_server.call_tool_async(self.metadata.name, *args, **kwargs)
            )
            return ToolResponse.success(blocks, tool_name=self.metadata.name)
        except Exception as e:
            return ToolResponse.error(
                f"Error calling MCP tool '{self.metadata.name}': {e}",
                tool_name=self.metadata.name,
            )

    @override
    def get_tool_execution_metadata(
        self, parameters: Mapping[str, Any]
    ) -> Mapping[str, Any]:
        if self.mcp_server_name is None:
            return {}
        return {ToolExecutionMetadataKeys.MCP_SERVER: self.mcp_server_name}

    @override
    def close(self) -> None:
        if self.mcp_server is not None:
            try:
                self.mcp_server.close()
            finally:
                self.mcp_server = None


class MCPPrompt(Prompt):
    """MCP prompt definition that extends the base Prompt class.

    This represents a prompt managed by an MCP server.
    """

    name: str
    title: str | None
    description: str | None = None
    prompt_arguments: list[PromptArgument] = Field(default_factory=list)
    mcp_server: "MCPServer" = Field(default=None)

    def _check_arguments(self, **kwargs: str) -> Dict[str, str]:
        if self.mcp_server is None:
            msg = "MCP prompt requires a reference to the MCP server"
            raise ValueError(msg)

        arguments = {}
        for argument in self.prompt_arguments:
            if argument.name in kwargs:
                arguments[argument.name] = kwargs[argument.name]
            elif argument.required:
                msg = f"Missing required argument {argument.name}"
                raise RuntimeError(msg)
        return arguments

    @override
    def format_string(self, **arguments: str) -> str:
        """Get the prompt from the MCP server with optional arguments..

        Returns a text representation of the prompt.
        """
        text = "\n".join(
            message.text for message in self.format_messages(variables=arguments)
        )
        return text

    @override
    def format_messages(
        self,
        role: MessageRole = MessageRole.SYSTEM,
        variables: Mapping[str, str] | None = None,
    ) -> List[ChatMessage]:
        """Get the prompt from the MCP server with optional arguments.

        Returns a list of messages formatted according to the MCP server.
        """
        arguments = self._check_arguments(**(variables or {}))
        return self.mcp_server.get_prompt(self.name, arguments)

    @override
    def close(self) -> None:
        if self.mcp_server is not None:
            try:
                self.mcp_server.close()
            finally:
                self.mcp_server = None


class MCPServer(Resource, ABC):
    """Resource representing an MCP server and exposing its tools/prompts.

    This is a logical container for MCP tools and prompts; it is not directly invokable.
    """

    model_config = ConfigDict(arbitrary_types_allowed=True)

    # HTTP connection parameters
    endpoint: str
    headers: Dict[str, Any] | None = None
    timeout: timedelta = timedelta(seconds=30)
    sse_read_timeout: timedelta = timedelta(minutes=5)
    auth: AnyMCPAuth | None = None
    max_retries: int = Field(
        default=DEFAULT_MAX_RETRIES,
        ge=0,
        strict=True,
        validation_alias=AliasChoices("max_retries", "maxRetries"),
    )
    initial_backoff: timedelta = Field(
        default=DEFAULT_INITIAL_BACKOFF,
        ge=timedelta(0),
        validation_alias=AliasChoices("initial_backoff", "initialBackoff"),
    )
    max_backoff: timedelta = Field(
        default=DEFAULT_MAX_BACKOFF,
        ge=timedelta(0),
        validation_alias=AliasChoices("max_backoff", "maxBackoff"),
    )

    session: ClientSession = Field(default=None, exclude=True)
    connection_context: AsyncExitStack = Field(default=None, exclude=True)

    # The httpx.Auth built from ``auth``, kept so that every connection of this
    # server shares it: an OAuth provider keeps its tokens between connections.
    _httpx_auth: tuple[MCPAuth, httpx.Auth] | None = PrivateAttr(default=None)

    @field_validator("timeout", "sse_read_timeout", mode="before")
    @classmethod
    def validate_timeout(cls, value: Any) -> timedelta:
        """Parse a positive MCP timeout."""
        duration = parse_duration(value)
        if duration <= timedelta(0):
            msg = "timeout must be a positive duration."
            raise ValueError(msg)
        return duration

    @field_validator("initial_backoff", "max_backoff", mode="before")
    @classmethod
    def validate_backoff(cls, value: Any) -> timedelta:
        """Parse an MCP retry backoff duration."""
        return parse_duration(value)

    @model_validator(mode="after")
    def _validate_retry_bounds(self) -> "MCPServer":
        if self.max_backoff < self.initial_backoff:
            msg = (
                "max_backoff must be >= initial_backoff, "
                f"but was {self.max_backoff} < {self.initial_backoff}."
            )
            raise ValueError(msg)
        return self

    @field_validator("auth", mode="before")
    @classmethod
    def validate_auth(cls, value: Any) -> Any:
        """Reject auth values that are not an auth configuration.

        Raises:
            TypeError: If ``value`` is a string or an ``httpx.Auth`` instance.
                Pydantic passes a TypeError through unchanged, so the message
                never repeats the value, which may hold a credential.
        """
        if isinstance(value, str):
            msg = (
                "auth must be an auth configuration (BasicAuth, BearerTokenAuth, "
                "ApiKeyAuth or CustomAuth) or a mapping with an 'authType' key, "
                "not a string. Pickled auth values are no longer supported."
            )
            raise TypeError(msg)
        if isinstance(value, httpx.Auth):
            msg = (
                f"auth must be an auth configuration, not an httpx.Auth instance "
                f"({type(value).__name__}). Use BasicAuth, BearerTokenAuth or "
                f"ApiKeyAuth, or CustomAuth with a factory that returns the "
                f"httpx.Auth."
            )
            raise TypeError(msg)
        return value

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        return ResourceType.MCP_SERVER

    def _is_valid_http_url(self) -> bool:
        """Check if the endpoint is a valid HTTP URL."""
        try:
            parsed = urlparse(self.endpoint)
            return parsed.scheme in ("http", "https") and bool(parsed.netloc)
        except Exception:
            return False

    def _get_httpx_auth(self) -> httpx.Auth | None:
        """Build the httpx.Auth for ``auth`` on first use and reuse it after."""
        if self.auth is None:
            return None
        if self._httpx_auth is None or self._httpx_auth[0] is not self.auth:
            self._httpx_auth = (self.auth, self.auth.to_httpx_auth())
        return self._httpx_auth[1]

    def _create_http_client(self) -> httpx.AsyncClient:
        """Create the HTTP client for one connection."""
        return httpx.AsyncClient(
            headers=self.headers,
            timeout=httpx.Timeout(
                self.timeout.total_seconds(),
                read=self.sse_read_timeout.total_seconds(),
            ),
            auth=self._get_httpx_auth(),
            # mcp 1.24 to 1.29 follow redirects through the client, as their
            # deprecated ``streamablehttp_client`` did. mcp 1.30 follows
            # same-origin redirects itself and ignores this setting.
            follow_redirects=True,
        )

    @asynccontextmanager
    async def _get_session(self) -> AsyncIterator[ClientSession]:
        """Get or create an MCP client session using the official SDK's streamable
        HTTP transport.
        """
        if not self._is_valid_http_url():
            msg = f"Invalid HTTP endpoint: {self.endpoint}"
            raise ValueError(msg)

        http_client = self._create_http_client()
        async with (
            http_client,
            streamable_http_client(self.endpoint, http_client=http_client) as (
                read,
                write,
                _,
            ),
            # Bound every request by ``timeout``: without it a server that accepts
            # the connection but never answers would hang discovery at startup.
            ClientSession(read, write, read_timeout_seconds=self.timeout) as session,
        ):
            await session.initialize()
            yield session

    async def _cleanup_connection(self) -> None:
        """Clean up connection resources."""
        try:
            if self.connection_context is not None:
                await self.connection_context.aclose()
                self.connection_context = None
            self.session = None
        except Exception:
            pass

    async def _execute_with_retry(
        self,
        operation: Callable[[], Awaitable[_T]],
        operation_name: str,
    ) -> _T:
        """Execute an async MCP operation with binary exponential backoff."""
        attempt = 0
        window_seconds = self.initial_backoff.total_seconds()
        max_backoff_seconds = self.max_backoff.total_seconds()

        while True:
            try:
                return await operation()
            except Exception as exc:  # noqa: PERF203
                attempt += 1
                if not _is_retryable_mcp_exception(exc) or attempt > self.max_retries:
                    raise

                sleep_seconds = random.uniform(0.0, window_seconds)
                logger.warning(
                    "MCP operation '%s' on '%s' failed with transient error "
                    "(attempt %d/%d); retrying in %.3fs: %s",
                    operation_name,
                    self.endpoint,
                    attempt,
                    self.max_retries + 1,
                    sleep_seconds,
                    exc,
                )
                await asyncio.sleep(sleep_seconds)
                window_seconds = min(window_seconds * 2, max_backoff_seconds)

    async def call_tool_async(
        self, tool_name: str, *args: Any, **kwargs: Any
    ) -> List[DataContentBlock]:
        """Call a tool on the MCP server asynchronously.

        Returns:
            The result's content as text and media blocks, in order.

        Raises:
            RuntimeError: If the MCP response marks the tool result as an error.
            ValueError: If an embedded blob resource has no media type.
        """
        arguments = kwargs if kwargs else (args[0] if args else {})

        async def _call() -> Any:
            async with self._get_session() as session:
                return await session.call_tool(
                    tool_name,
                    arguments,
                    read_timeout_seconds=self.timeout,
                )

        result = await self._execute_with_retry(_call, f"call_tool:{tool_name}")

        if result.isError:
            # Report only the text items, so media payloads stay out of the message.
            text = "\n".join(
                item.text for item in result.content if isinstance(item, TextContent)
            )
            msg = f"MCP tool '{tool_name}' returned an error: {text}"
            raise RuntimeError(msg)

        return [to_content_block(item) for item in result.content]

    def list_tools(self) -> List[MCPTool]:
        """List available tool definitions from the MCP server."""
        return asyncio.run(self._list_tools_async())

    async def _list_tools_async(self) -> List[MCPTool]:
        """Async implementation of list_tools."""

        async def _list() -> Any:
            async with self._get_session() as session:
                return await session.list_tools()

        tools_response = await self._execute_with_retry(_list, "list_tools")

        tools = []
        for tool_data in tools_response.tools or []:
            metadata = ToolMetadata(
                name=tool_data.name,
                description=tool_data.description or "",
                args_schema=tool_data.inputSchema
                or {"type": "object", "properties": {}},
            )

            tool = MCPTool(
                metadata=metadata,
                mcp_server=self,
            )
            tools.append(tool)

        return tools

    def get_tool(self, name: str) -> MCPTool:
        """Get a single callable tool by name."""
        return asyncio.run(self._get_tool_async(name))

    async def _get_tool_async(self, name: str) -> MCPTool:
        """Async implementation of get_tool."""
        tools = await self._list_tools_async()
        for tool in tools:
            if tool.metadata.name == name:
                return tool
        msg = f"Tool '{name}' not found on MCP server at {self.endpoint}"
        raise ValueError(msg)

    def get_tool_metadata(self, name: str) -> ToolMetadata:
        """Get a single tool definition metadata by name."""
        tool = self.get_tool(name)
        return tool.metadata

    def list_prompts(self) -> List[MCPPrompt]:
        """List available prompts from the MCP server."""
        return asyncio.run(self._list_prompts_async())

    async def _list_prompts_async(self) -> List[MCPPrompt]:
        """Async implementation of list_prompts."""

        async def _list() -> Any:
            async with self._get_session() as session:
                # Check if the server supports prompts capability
                capabilities = session.get_server_capabilities()
                if capabilities is None or capabilities.prompts is None:
                    # Server does not support prompts
                    return None
                return await session.list_prompts()

        prompts_response = await self._execute_with_retry(_list, "list_prompts")
        if prompts_response is None:
            return []

        prompts = []
        for prompt_data in prompts_response.prompts or []:
            prompt = MCPPrompt(
                name=prompt_data.name,
                title=prompt_data.title,
                description=prompt_data.description,
                prompt_arguments=prompt_data.arguments,
                mcp_server=self,
            )
            prompts.append(prompt)

        return prompts

    def get_prompt(
        self, name: str, arguments: Dict[str, str] | None = None
    ) -> List[ChatMessage]:
        """Get a single prompt definition by name."""
        return asyncio.run(self._get_prompt_async(name, arguments))

    async def _get_prompt_async(
        self, name: str, arguments: Dict[str, str] | None = None
    ) -> List[ChatMessage]:
        """Async implementation of get_prompt."""

        async def _get() -> Any:
            async with self._get_session() as session:
                return await session.get_prompt(name, arguments)

        prompt = await self._execute_with_retry(_get, f"get_prompt:{name}")

        chat_messages = []
        for message in prompt.messages:
            if isinstance(message.content, TextContent):
                chat_messages.append(ChatMessage.of(message.role, message.content.text))
            else:
                err_msg = f"Unsupported content type: {type(message.content)}"
                raise TypeError(err_msg)

        return chat_messages

    @override
    def close(self) -> None:
        """Close the MCP server connection and clean up resources."""
        asyncio.run(self._cleanup_connection())
