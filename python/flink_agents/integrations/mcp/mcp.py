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
import logging
import random
from abc import ABC
from collections.abc import Awaitable, Callable
from contextlib import AsyncExitStack, asynccontextmanager
from datetime import timedelta
from typing import Any, AsyncIterator, Dict, List, Mapping, TypeVar
from urllib.parse import urlparse

import cloudpickle
import httpx
from mcp.client.session import ClientSession
from mcp.client.streamable_http import streamablehttp_client
from mcp.shared.exceptions import McpError
from mcp.types import PromptArgument, TextContent
from pydantic import (
    ConfigDict,
    Field,
    ValidationInfo,
    field_serializer,
    field_validator,
    model_validator,
)
from typing_extensions import override

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.duration import parse_duration
from flink_agents.api.prompts.prompt import Prompt
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.tools import ToolExecutionMetadataProvider, ToolResponse
from flink_agents.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agents.api.trace import (
    ToolExecutionMetadataKeys,
)
from flink_agents.integrations.mcp.utils import extract_mcp_content_item

logger = logging.getLogger(__name__)

_T = TypeVar("_T")

DEFAULT_MAX_RETRIES = 3
DEFAULT_INITIAL_BACKOFF = timedelta(milliseconds=100)
DEFAULT_MAX_BACKOFF = timedelta(seconds=10)

_RETRYABLE_HTTP_STATUS_CODES = frozenset({429, 503})
_RETRYABLE_MESSAGE_FRAGMENTS = (
    "HTTP 503",
    "HTTP 429",
    "Connection reset",
    "Connection refused",
    "Connection timed out",
)
_BASE_EXCEPTION_GROUP = getattr(builtins, "BaseExceptionGroup", None)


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

    if _BASE_EXCEPTION_GROUP is not None and isinstance(exc, _BASE_EXCEPTION_GROUP):
        sub_exceptions = exc.exceptions
        return bool(sub_exceptions) and all(
            _is_retryable_mcp_exception(sub, _visited) for sub in sub_exceptions
        )

    if isinstance(
        exc,
        (
            TimeoutError,
            ConnectionError,
            httpx.TimeoutException,
            httpx.NetworkError,
            httpx.RemoteProtocolError,
        ),
    ):
        return True

    if isinstance(exc, httpx.HTTPStatusError):
        return (
            exc.response is not None
            and exc.response.status_code in _RETRYABLE_HTTP_STATUS_CODES
        )

    if isinstance(exc, McpError):
        message = str(exc)
        if "Timed out" in message:
            return True

    message = str(exc)
    if any(fragment in message for fragment in _RETRYABLE_MESSAGE_FRAGMENTS):
        return True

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
            return asyncio.run(
                self.mcp_server.call_tool_async(self.metadata.name, *args, **kwargs)
            )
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
            if argument.required:
                if argument.name in kwargs:
                    arguments[argument.name] = kwargs[argument.name]
                else:
                    msg = f"Missing required argument {argument.name}"
                    raise RuntimeError(msg)
        return arguments

    @override
    def format_string(self, **arguments: str) -> str:
        """Get the prompt from the MCP server with optional arguments..

        Returns a text representation of the prompt.
        """
        text = "\n".join(message.text for message in self.format_messages(**arguments))
        return text

    @override
    def format_messages(
        self, role: MessageRole = MessageRole.SYSTEM, **arguments: str
    ) -> List[ChatMessage]:
        """Get the prompt from the MCP server with optional arguments.

        Returns a list of messages formatted according to the MCP server.
        """
        arguments = self._check_arguments(**arguments)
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
    auth: httpx.Auth | None = None
    max_retries: int = DEFAULT_MAX_RETRIES
    initial_backoff: timedelta = DEFAULT_INITIAL_BACKOFF
    max_backoff: timedelta = DEFAULT_MAX_BACKOFF

    session: ClientSession = Field(default=None, exclude=True)
    connection_context: AsyncExitStack = Field(default=None, exclude=True)

    @field_validator("timeout", "sse_read_timeout", mode="before")
    @classmethod
    def validate_timeout(cls, value: Any) -> timedelta:
        """Parse a positive MCP timeout."""
        duration = parse_duration(value)
        if duration <= timedelta(0):
            msg = "timeout must be a positive duration."
            raise ValueError(msg)
        return duration

    @field_validator("max_retries", mode="before")
    @classmethod
    def validate_max_retries(cls, value: Any) -> int:
        """Validate that max_retries is a non-negative integer."""
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            msg = f"max_retries must be a non-negative integer, but was {value!r}."
            raise ValueError(msg)
        return value

    @field_validator("initial_backoff", "max_backoff", mode="before")
    @classmethod
    def validate_backoff(cls, value: Any, info: ValidationInfo) -> timedelta:
        """Parse a non-negative MCP retry backoff duration."""
        duration = parse_duration(value)
        if duration < timedelta(0):
            msg = f"{info.field_name} must be a non-negative duration."
            raise ValueError(msg)
        return duration

    @model_validator(mode="after")
    def _validate_retry_bounds(self) -> "MCPServer":
        if self.max_backoff < self.initial_backoff:
            msg = (
                "max_backoff must be >= initial_backoff, "
                f"but was {self.max_backoff} < {self.initial_backoff}."
            )
            raise ValueError(msg)
        return self

    @field_serializer("auth")
    def __serialize_auth(self, auth: httpx.Auth | None) -> str | None:
        if auth is None:
            return auth
        return base64.b64encode(cloudpickle.dumps(auth)).decode()

    @model_validator(mode="before")
    def __custom_deserialize(self) -> "MCPServer":
        if "auth" in self:
            auth = self["auth"]
            if auth and isinstance(auth, str):
                self["auth"] = cloudpickle.loads(base64.b64decode(auth))
        return self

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

    @asynccontextmanager
    async def _get_session(self) -> AsyncIterator[ClientSession]:
        """Get or create an MCP client session using the official SDK's streamable
        HTTP transport.
        """
        if not self._is_valid_http_url():
            msg = f"Invalid HTTP endpoint: {self.endpoint}"
            raise ValueError(msg)

        async with (
            streamablehttp_client(
                url=self.endpoint,
                headers=self.headers,
                timeout=self.timeout,
                sse_read_timeout=self.sse_read_timeout,
                auth=self.auth,
            ) as (read, write, _),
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

    async def call_tool_async(self, tool_name: str, *args: Any, **kwargs: Any) -> Any:
        """Call a tool on the MCP server asynchronously.

        Raises:
            RuntimeError: If the MCP response marks the tool result as an error.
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

        content = [extract_mcp_content_item(item) for item in result.content]
        if result.isError:
            msg = f"MCP tool '{tool_name}' returned an error: {content}"
            raise RuntimeError(msg)

        return content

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
