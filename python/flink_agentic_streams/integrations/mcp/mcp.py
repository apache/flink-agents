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
import re
from abc import ABC
from collections.abc import Awaitable, Callable
from contextlib import AsyncExitStack, asynccontextmanager
from datetime import timedelta
from typing import Annotated, Any, AsyncIterator, ClassVar, Dict, List, Mapping, TypeVar
from urllib.parse import urlparse

import httpx
from mcp import types as mcp_types
from mcp.client.session import ClientSession
from mcp.client.streamable_http import streamable_http_client
from mcp.shared.exceptions import McpError
from mcp.types import PromptArgument, TextContent
from pydantic import (
    ConfigDict,
    Field,
    PrivateAttr,
    TypeAdapter,
    ValidationError,
    model_validator,
)
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    DataContentBlock,
    MessageRole,
    TextBlock,
)
from flink_agentic_streams.api.configuration import NumericRange
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource import Resource, ResourceName, ResourceType
from flink_agentic_streams.api.resource_configuration import ResourceConfiguration
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import Experimental, stable
from flink_agentic_streams.api.tools import ToolExecutionMetadataProvider, ToolResponse
from flink_agentic_streams.api.tools._argument_binding import (
    _BoundToolArguments,
    _extract_dict_arguments,
)
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agentic_streams.api.trace import (
    ToolExecutionMetadataKeys,
)
from flink_agentic_streams.integrations.mcp.auth import (
    AnyMCPAuth,
    ApiKeyAuth,
    BearerTokenAuth,
    MCPAuth,
)
from flink_agentic_streams.integrations.mcp.utils import to_content_block

try:
    from exceptiongroup import BaseExceptionGroup as _BackportBaseExceptionGroup
except ImportError:  # pragma: no cover
    _BackportBaseExceptionGroup = None

logger = logging.getLogger(__name__)

_T = TypeVar("_T")
_Page = TypeVar("_Page", bound=mcp_types.PaginatedResult)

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


async def _list_pages(fetch: Callable[..., Awaitable[_Page]]) -> AsyncIterator[_Page]:
    """Follow opaque cursors within a single MCP session and retry attempt."""
    seen: set[str] = set()
    page = await fetch()
    while True:
        yield page
        cursor = page.nextCursor
        if cursor is None:
            return
        if cursor in seen:
            msg = "MCP server returned a repeated pagination cursor"
            raise RuntimeError(msg)
        seen.add(cursor)
        page = await fetch(params=mcp_types.PaginatedRequestParams(cursor=cursor))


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


class _MCPToolError(RuntimeError):
    """An error the MCP server itself reported as the result of a tool call."""


def _failure_reason(exc: BaseException) -> str:
    """Return the message of an exception, or its class name when it has none.

    The MCP session wraps errors in exception groups, whose own message names no cause,
    so the reasons of the grouped exceptions are returned instead.
    """
    if isinstance(exc, _EXCEPTION_GROUP_TYPES):
        return "; ".join(_failure_reason(sub) for sub in exc.exceptions)
    return str(exc) or type(exc).__name__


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
    def _bind_arguments(
        self, args: tuple, kwargs: Mapping[str, Any]
    ) -> _BoundToolArguments:
        return _BoundToolArguments.from_dict(args, kwargs)

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        """Call the MCP tool with the given arguments.

        The text of an error result (``isError``) returned by the MCP server is shown
        to the model. For any other failure, such as a lost connection or a JSON-RPC
        error, the model sees only that the call failed, and the reason is kept in
        ``error_message``.
        """
        if self.mcp_server is None:
            return ToolResponse.error(
                "MCP tool call requires a reference to the MCP server"
            )

        try:
            blocks = asyncio.run(
                self.mcp_server.call_tool_async(self.metadata.name, *args, **kwargs)
            )
            return ToolResponse.success(blocks)
        except _MCPToolError as e:
            return ToolResponse.error(
                f"Error calling MCP tool '{self.metadata.name}': {e}"
            )
        except Exception as e:
            return ToolResponse(
                blocks=[
                    TextBlock(text=f"Error calling MCP tool '{self.metadata.name}'.")
                ],
                error_message=_failure_reason(e),
            )

    @override
    def get_tool_execution_metadata(
        self, parameters: Mapping[str, Any]
    ) -> Mapping[str, Any]:
        if self.mcp_server_name is None:
            return {}
        return {ToolExecutionMetadataKeys.MCP_SERVER: self.mcp_server_name}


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


_AUTH_ADAPTER = TypeAdapter(AnyMCPAuth)
# ASCII control characters other than horizontal tab.
_HEADER_CONTROL_CHARACTER = re.compile(r"[\x00-\x08\x0a-\x1f\x7f]")
_URL_SPACE_OR_CONTROL = re.compile(r"[\s\x00-\x1f\x7f]")


@stable(since=V1_0_0)
class MCPServerConfiguration(ResourceConfiguration):
    """Initialization parameters for the MCP server."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.MCP_SERVER

    ENDPOINT: ClassVar[ResourceOption[str]] = ResourceOption(
        "endpoint",
        str,
        required=True,
        description="Full HTTP or HTTPS URL of the MCP server, including its path.",
    )
    HEADERS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "headers", dict, description="Custom HTTP headers with string names and values."
    )
    AUTH: Annotated[ResourceOption[MCPAuth], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "auth",
            MCPAuth,
            description="Authentication configuration. Built-in auth replaces conflicting headers.",
        )
    )
    TIMEOUT: ClassVar[ResourceOption[timedelta]] = ResourceOption(
        "timeout",
        timedelta,
        timedelta(seconds=30),
        description="Positive HTTP and MCP request timeout. Integers are milliseconds.",
    )
    SSE_READ_TIMEOUT: ClassVar[ResourceOption[timedelta]] = ResourceOption(
        "sse_read_timeout",
        timedelta,
        timedelta(minutes=5),
        description="Positive HTTP stream read timeout. Integers are milliseconds.",
    )
    # Java counts attempts in an int, so the last of max_retries + 1 attempts must fit.
    # Backoff windows need no extra bound: timedelta ends just below 1,000,000,000
    # days, where Java's long window arithmetic cannot overflow.
    MAX_RETRIES: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_retries",
        int,
        DEFAULT_MAX_RETRIES,
        constraint=NumericRange.closed(0, 2**31 - 2),
        description="Maximum retries after a transient failure. Zero disables retries.",
    )
    INITIAL_BACKOFF: ClassVar[ResourceOption[timedelta]] = ResourceOption(
        "initial_backoff",
        timedelta,
        DEFAULT_INITIAL_BACKOFF,
        description="Initial retry window in non-negative whole milliseconds.",
    )
    MAX_BACKOFF: ClassVar[ResourceOption[timedelta]] = ResourceOption(
        "max_backoff",
        timedelta,
        DEFAULT_MAX_BACKOFF,
        description="Maximum retry window in whole milliseconds, at least initial_backoff.",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Normalize legacy keys and validate settings before opening a connection."""
        values = dict(arguments)
        for alias, option in (
            ("maxRetries", self.MAX_RETRIES),
            ("initialBackoff", self.INITIAL_BACKOFF),
            ("maxBackoff", self.MAX_BACKOFF),
        ):
            key = option.get_key()
            if alias in values:
                if key in values:
                    msg = f"Specify only one of {key} and {alias}."
                    raise ValueError(msg)
                values[key] = values.pop(alias)

        retries = values.get("max_retries")
        # Python int() also accepts whitespace and underscores, unlike Java.
        if isinstance(retries, str) and not re.fullmatch(r"[+-]?\d+", retries):
            msg = "max_retries: expected a decimal integer string."
            raise ValueError(msg)
        try:
            if values.get("auth") is not None:
                values["auth"] = self._parse_auth(values["auth"])
            super().__init__(values)
        except ValidationError as exc:
            # A missing field can otherwise expose the entire input, including auth.
            error = exc.errors(include_input=False)[0]
            field = ".".join(map(str, error["loc"]))
            detail = error["msg"]
            if error["type"] == "union_tag_invalid":
                detail = "authType does not match any of the expected tags."
            elif field == "custom.factory":
                detail = "Expected a factory of the form <module>:<qualname>."
            msg = f"{field or 'auth'}: {detail}"
            raise ValueError(msg) from None

        self._validate_endpoint(self.get(self.ENDPOINT))
        headers = self.get(self.HEADERS)
        if headers is not None and any(
            not isinstance(key, str) or not isinstance(value, str)
            for key, value in headers.items()
        ):
            msg = "headers: expected string names and values."
            raise ValueError(msg)
        header_texts = [text for item in (headers or {}).items() for text in item]
        auth = self.get(self.AUTH)
        auth_texts: tuple[str, ...] = ()
        if isinstance(auth, BearerTokenAuth):
            auth_texts = (auth.token,)
        elif isinstance(auth, ApiKeyAuth):
            auth_texts = (auth.header_name, auth.api_key)
        for option, texts in ((self.HEADERS, header_texts), (self.AUTH, auth_texts)):
            # The HTTP clients reject these on first use and echo the header value.
            if any(_HEADER_CONTROL_CHARACTER.search(text) for text in texts):
                msg = (
                    f"{option.get_key()}: HTTP header names and values must not "
                    "contain control characters."
                )
                raise ValueError(msg)
        for option in (self.TIMEOUT, self.SSE_READ_TIMEOUT):
            if self.get(option) <= timedelta(0):
                msg = f"{option.get_key()} must be a positive duration."
                raise ValueError(msg)
        for option in (self.INITIAL_BACKOFF, self.MAX_BACKOFF):
            duration = self.get(option)
            if duration < timedelta(0) or duration.microseconds % 1000:
                msg = f"{option.get_key()} must be non-negative whole milliseconds."
                raise ValueError(msg)
        if self.get(self.MAX_BACKOFF) < self.get(self.INITIAL_BACKOFF):
            msg = "max_backoff must be >= initial_backoff."
            raise ValueError(msg)

    @staticmethod
    def _validate_endpoint(endpoint: str) -> None:
        try:
            parsed = urlparse(endpoint)
            _ = parsed.port  # Access validates the port and its range.
            if (
                parsed.scheme in ("http", "https")
                and parsed.hostname
                and not _URL_SPACE_OR_CONTROL.search(endpoint)
            ):
                return
        except ValueError:
            pass
        msg = "endpoint: expected an HTTP or HTTPS URL with a host."
        raise ValueError(msg)

    @staticmethod
    def _parse_auth(value: Any) -> MCPAuth:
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
        return _AUTH_ADAPTER.validate_python(value)


class MCPServer(Resource, ABC):
    """Resource representing an MCP server and exposing its tools/prompts.

    This is a logical container for MCP tools and prompts; it is not directly invokable.
    """

    model_config = ConfigDict(arbitrary_types_allowed=True, hide_input_in_errors=True)

    endpoint: str
    headers: Dict[str, str] | None = None
    timeout: timedelta = MCPServerConfiguration.TIMEOUT.get_default_value()
    sse_read_timeout: timedelta = (
        MCPServerConfiguration.SSE_READ_TIMEOUT.get_default_value()
    )
    auth: AnyMCPAuth | None = None
    max_retries: int = MCPServerConfiguration.MAX_RETRIES.get_default_value()
    initial_backoff: timedelta = (
        MCPServerConfiguration.INITIAL_BACKOFF.get_default_value()
    )
    max_backoff: timedelta = MCPServerConfiguration.MAX_BACKOFF.get_default_value()

    session: ClientSession = Field(default=None, exclude=True)
    connection_context: AsyncExitStack = Field(default=None, exclude=True)

    # The httpx.Auth built from ``auth``, kept so that every connection of this
    # server shares it: an OAuth provider keeps its tokens between connections.
    _httpx_auth: tuple[MCPAuth, httpx.Auth] | None = PrivateAttr(default=None)

    @model_validator(mode="before")
    @classmethod
    def _parse_options(cls, data: Any) -> Any:
        if not isinstance(data, Mapping):
            return data
        arguments = dict(data)
        internal = {
            key: arguments.pop(key)
            for key in ("resource_context", "session", "connection_context")
            if key in arguments
        }
        config = MCPServerConfiguration.from_arguments(arguments)
        return {**config._as_arguments(), **internal}

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        return ResourceType.MCP_SERVER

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
        arguments = _extract_dict_arguments(args, kwargs)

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
            raise _MCPToolError(msg)

        return [to_content_block(item) for item in result.content]

    def list_tools(self) -> List[MCPTool]:
        """List available tool definitions from the MCP server."""
        return asyncio.run(self._list_tools_async())

    async def _list_tools_async(self) -> List[MCPTool]:
        """Async implementation of list_tools."""

        async def _list() -> list[mcp_types.Tool]:
            async with self._get_session() as session:
                return [
                    tool
                    async for page in _list_pages(session.list_tools)
                    for tool in page.tools
                ]

        tool_definitions = await self._execute_with_retry(_list, "list_tools")

        tools = []
        for tool_data in tool_definitions:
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

        async def _list() -> list[mcp_types.Prompt]:
            async with self._get_session() as session:
                capabilities = session.get_server_capabilities()
                if capabilities is None or capabilities.prompts is None:
                    return []
                return [
                    prompt
                    async for page in _list_pages(session.list_prompts)
                    for prompt in page.prompts
                ]

        prompt_definitions = await self._execute_with_retry(_list, "list_prompts")

        prompts = []
        for prompt_data in prompt_definitions:
            prompt = MCPPrompt(
                name=prompt_data.name,
                title=prompt_data.title,
                description=prompt_data.description,
                prompt_arguments=prompt_data.arguments or [],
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
