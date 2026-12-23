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
"""Discovery of a Java MCP server through the Python resource cache.

A Java server arrives as a ``JavaMCPServer`` wrapper holding the Java instance.
Python discovery asks that instance what it advertises and registers Java
wrappers for it, so the ordinary ``has_resource``/``get_resource`` lookup
answers for Java-owned MCP resources, and no Java-only fallback path exists.
"""

from typing import Any

from flink_agents.api.resource import JavaResourceDescriptor, ResourceType
from flink_agents.api.tools.tool import ToolType
from flink_agents.api.trace import ToolExecutionMetadataKeys
from flink_agents.plan.resource.java.java_mcp import (
    JavaMCPPrompt,
    JavaMCPServer,
    JavaMCPTool,
)
from flink_agents.plan.resource_provider import JavaResourceProvider
from flink_agents.runtime.mcp_resource_discovery import discover_mcp_resources
from flink_agents.runtime.resource_cache import ResourceCache

_INPUT_SCHEMA = '{"type": "object", "properties": {"a": {"type": "integer"}}}'


class _FakeJavaTool:
    """Stand-in for a Java ``MCPTool`` instance."""

    def __init__(self, name: str, description: str) -> None:
        self.name = name
        self.description = description


class _FakeJavaPrompt:
    """Stand-in for a Java ``MCPPrompt`` instance."""

    def __init__(self, name: str) -> None:
        self.name = name
        self.closes = 0

    def getName(self) -> str:
        return self.name

    def close(self) -> None:
        self.closes += 1


class _FakeJavaServer:
    """Stand-in for a Java ``MCPServer`` instance."""

    def __init__(
        self, tools: list[_FakeJavaTool], prompts: list[_FakeJavaPrompt]
    ) -> None:
        self.tools = tools
        self.prompts = prompts
        self.listed_tools = 0
        self.listed_prompts = 0

    def listTools(self) -> list[_FakeJavaTool]:
        self.listed_tools += 1
        return self.tools

    def supportsPrompts(self) -> bool:
        return True

    def listPrompts(self) -> list[_FakeJavaPrompt]:
        self.listed_prompts += 1
        return self.prompts


class _ToolsOnlyJavaServer:
    """Stand-in for a custom server that advertises tools only."""

    def listTools(self) -> list[_FakeJavaTool]:
        return [_FakeJavaTool("java_add", "Add two numbers")]

    def supportsPrompts(self) -> bool:
        return False


class _FakeJavaBridge:
    """Stand-in for the Java resource adapter, recording what crosses it."""

    def __init__(self, server: Any) -> None:
        self.server = server
        self.lookups: list[tuple[str, str]] = []
        self.invocations: list[tuple[Any, dict[str, Any]]] = []

    def getResource(self, name: str, resource_type: str) -> Any:
        self.lookups.append((name, resource_type))
        return self.server

    def getToolMetadata(self, tool: _FakeJavaTool) -> dict[str, str]:
        return {
            "name": tool.name,
            "description": tool.description,
            "inputSchema": _INPUT_SCHEMA,
        }

    def invokeToolInstance(
        self, tool: _FakeJavaTool, arguments: dict[str, Any]
    ) -> dict:
        self.invocations.append((tool, arguments))
        return {
            "__flink_agents_tool_result__": "response",
            "metadata": {"server": "java_mcp"},
            "success": True,
            "error": None,
            "execution_time_ms": 7,
            "tool_name": tool.name,
            "blocks": [{"type": "text", "text": str(arguments["a"] + arguments["b"])}],
        }


def _java_mcp_provider(name: str) -> JavaResourceProvider:
    """Declare a YAML ``type: java`` MCP server, as Python load_yaml does."""
    return JavaResourceProvider.get(
        name,
        JavaResourceDescriptor(
            clazz="org.apache.flink.agents.integrations.mcp.MCPServer"
        ),
        ResourceType.MCP_SERVER,
    )


def _server() -> _FakeJavaServer:
    return _FakeJavaServer(
        [_FakeJavaTool("java_add", "Add two numbers")],
        [_FakeJavaPrompt("ask_sum")],
    )


def _cache_with_java_server(bridge: _FakeJavaBridge) -> ResourceCache:
    """Build a cache whose only declaration is a YAML ``type: java`` MCP server."""
    cache = ResourceCache(
        {ResourceType.MCP_SERVER: {"java_mcp": _java_mcp_provider("java_mcp")}}
    )
    cache.set_java_resource_adapter(bridge)
    return cache


def test_java_declaration_becomes_a_server_wrapper() -> None:
    bridge = _FakeJavaBridge(_server())
    cache = _cache_with_java_server(bridge)

    server = cache.get_resource("java_mcp", ResourceType.MCP_SERVER)

    assert isinstance(server, JavaMCPServer)
    # The generic creation path resolved the Java instance and handed it over.
    assert bridge.lookups == [("java_mcp", "mcp_server")]


def test_discovery_registers_the_advertised_tools_and_prompts() -> None:
    server = _server()
    cache = _cache_with_java_server(_FakeJavaBridge(server))

    discover_mcp_resources(cache)

    # The wrapper asks the Java instance directly, without a listing bridge method.
    assert server.listed_tools == 1
    assert server.listed_prompts == 1
    # has_resource now answers for Java-owned names, because they are registered
    # here instead of being resolved lazily through a Java-only fallback.
    assert cache.has_resource("java_add", ResourceType.TOOL)
    assert cache.has_resource("ask_sum", ResourceType.PROMPT)

    tool = cache.get_resource("java_add", ResourceType.TOOL)
    assert isinstance(tool, JavaMCPTool)
    assert tool.tool_type() == ToolType.MCP
    assert tool.metadata.description == "Add two numbers"
    assert tool.metadata.args_schema == {
        "type": "object",
        "properties": {"a": {"type": "integer"}},
    }
    # Discovery tags the tool with the server it came from, so the MCP execution
    # metadata and the per-server metrics survive the bridge.
    assert cache._mcp_server_for_tool("java_add") == "java_mcp"
    assert tool.get_tool_execution_metadata({}) == {
        ToolExecutionMetadataKeys.MCP_SERVER: "java_mcp"
    }

    prompt = cache.get_resource("ask_sum", ResourceType.PROMPT)
    assert isinstance(prompt, JavaMCPPrompt)


def test_discovered_tool_executes_in_java() -> None:
    server = _server()
    bridge = _FakeJavaBridge(server)
    cache = _cache_with_java_server(bridge)
    discover_mcp_resources(cache)

    response = cache.get_resource("java_add", ResourceType.TOOL).call(a=1, b=2)

    # The wrapper holds the Java tool instance, so the call crosses with it instead
    # of resolving the tool by resource name on every invocation.
    assert bridge.invocations[0][0] is server.tools[0]
    assert bridge.lookups == [("java_mcp", "mcp_server")]
    assert [tool.name for tool, _ in bridge.invocations] == ["java_add"]
    assert bridge.invocations[0][1] == {"a": 1, "b": 2}
    assert response.is_success()
    assert response.execution_time_ms == 7
    assert response.to_result_block("call-1").text == "3"


def test_tools_only_server_advertises_no_prompts() -> None:
    cache = _cache_with_java_server(_FakeJavaBridge(_ToolsOnlyJavaServer()))

    discover_mcp_resources(cache)

    # A custom server may support tools only and not implement listPrompts() at
    # all, which Java discovery tolerates; asking supportsPrompts() first keeps
    # the Python side from failing on a method the server does not declare.
    assert cache.has_resource("java_add", ResourceType.TOOL)
    assert not cache.has_resource("ask_sum", ResourceType.PROMPT)


def test_closing_the_cache_leaves_the_java_instances_to_java() -> None:
    server = _server()
    cache = _cache_with_java_server(_FakeJavaBridge(server))
    discover_mcp_resources(cache)

    cache.close()

    # Java owns the server and everything it advertises. Closing the Python scope
    # must not reach through the wrapper and close Java's prompt, which would also
    # close the server each wrapper shares.
    assert server.prompts[0].closes == 0
