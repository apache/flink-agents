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

Python discovery wraps the tools and prompts already registered by Java.
The Python cache resolves these proxies through ordinary resource lookup.
"""

from typing import Any

from flink_agentic_streams.api.resource import JavaResourceDescriptor, ResourceType
from flink_agentic_streams.api.tools.tool import ToolType
from flink_agentic_streams.api.trace import ToolExecutionMetadataKeys
from flink_agentic_streams.plan.resource.java.java_mcp import (
    JavaMCPPrompt,
    JavaMCPServer,
    JavaMCPTool,
)
from flink_agentic_streams.plan.resource_provider import JavaResourceProvider
from flink_agentic_streams.runtime.mcp_resource_discovery import discover_mcp_resources
from flink_agentic_streams.runtime.resource_cache import ResourceCache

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


class _FakeJavaDiscoveryResult:
    """Stand-in for a Java ``MCPDiscoveryResult``."""

    def __init__(
        self, tools: list[_FakeJavaTool], prompts: list[_FakeJavaPrompt]
    ) -> None:
        self.tools = tools
        self.prompts = prompts

    def getTools(self) -> list[_FakeJavaTool]:
        return self.tools

    def getPrompts(self) -> list[_FakeJavaPrompt]:
        return self.prompts


class _FakeJavaBridge:
    """Stand-in for the Java resource adapter, recording what crosses it."""

    def __init__(self, result: _FakeJavaDiscoveryResult) -> None:
        self.result = result
        self.lookups: list[str] = []
        self.invocations: list[tuple[Any, dict[str, Any]]] = []

    def getMcpResources(self, server_name: str) -> _FakeJavaDiscoveryResult:
        self.lookups.append(server_name)
        return self.result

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
            "error": None,
            "blocks": [{"type": "text", "text": str(arguments["a"] + arguments["b"])}],
        }


def _java_mcp_provider(name: str) -> JavaResourceProvider:
    """Declare a YAML ``type: java`` MCP server, as Python load_yaml does."""
    return JavaResourceProvider.get(
        name,
        JavaResourceDescriptor(
            clazz="org.apache.flink.agenticstreams.integrations.mcp.MCPServer"
        ),
        ResourceType.MCP_SERVER,
    )


def _discovery_result() -> _FakeJavaDiscoveryResult:
    return _FakeJavaDiscoveryResult(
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
    bridge = _FakeJavaBridge(_discovery_result())
    cache = _cache_with_java_server(bridge)

    server = cache.get_resource("java_mcp", ResourceType.MCP_SERVER)

    assert isinstance(server, JavaMCPServer)
    assert bridge.lookups == ["java_mcp"]


def test_discovery_registers_the_advertised_tools_and_prompts() -> None:
    result = _discovery_result()
    cache = _cache_with_java_server(_FakeJavaBridge(result))

    discover_mcp_resources(cache)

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
    result = _discovery_result()
    bridge = _FakeJavaBridge(result)
    cache = _cache_with_java_server(bridge)
    discover_mcp_resources(cache)

    response = cache.get_resource("java_add", ResourceType.TOOL).call(a=1, b=2)

    # The wrapper holds the Java tool instance, so the call crosses with it instead
    # of resolving the tool by resource name on every invocation.
    assert bridge.invocations[0][0] is result.tools[0]
    assert bridge.lookups == ["java_mcp"]
    assert [tool.name for tool, _ in bridge.invocations] == ["java_add"]
    assert bridge.invocations[0][1] == {"a": 1, "b": 2}
    assert response.is_success()
    assert response.get_text() == "3"


def test_tools_only_server_advertises_no_prompts() -> None:
    result = _FakeJavaDiscoveryResult(
        [_FakeJavaTool("java_add", "Add two numbers")], []
    )
    cache = _cache_with_java_server(_FakeJavaBridge(result))
    discover_mcp_resources(cache)

    assert cache.has_resource("java_add", ResourceType.TOOL)
    assert not cache.has_resource("ask_sum", ResourceType.PROMPT)


def test_closing_the_cache_leaves_the_java_instances_to_java() -> None:
    result = _discovery_result()
    cache = _cache_with_java_server(_FakeJavaBridge(result))
    discover_mcp_resources(cache)

    cache.close()

    # Java owns the server and everything it advertises. Closing the Python scope
    # must not reach through the wrapper and close Java's prompt, which would also
    # close the server each wrapper shares.
    assert result.prompts[0].closes == 0
