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
#  limitations under the License.
#################################################################################
"""Discovery of a Java MCP server through the Python resource cache.

A Java server arrives as a ``JavaMCPServer`` wrapper. Python discovery asks the
bridge what the server advertises and registers Java wrappers for it, so the
ordinary ``has_resource``/``get_resource`` lookup answers for Java-owned MCP
resources, and no Java-only fallback path exists.
"""

from typing import Any

import pytest

from flink_agents.api.chat_message import MessageRole
from flink_agents.api.resource import JavaResourceDescriptor, ResourceType
from flink_agents.api.tools.tool import ToolMetadata
from flink_agents.plan.resource.java.java_resource_wrapper import (
    JavaMCPServer,
    JavaPrompt,
    JavaTool,
)
from flink_agents.plan.resource_provider import JavaResourceProvider
from flink_agents.runtime.mcp_resource_discovery import discover_mcp_resources
from flink_agents.runtime.resource_cache import ResourceCache

_ADD_TOOL = {
    "name": "java_add",
    "description": "Add two numbers",
    "input_schema": '{"type": "object", "properties": {"a": {"type": "integer"}}}',
}


class _FakeJavaPrompt:
    """Stand-in for a Java ``MCPPrompt`` reached through the bridge."""

    description = "Ask for a sum"

    def __init__(self) -> None:
        self.closes = 0

    def formatString(self, kwargs: dict[str, str]) -> str:
        return f"Can you sum {kwargs.get('a')} and {kwargs.get('b')}?"

    def close(self) -> None:
        self.closes += 1


class _FakeJavaBridge:
    """Stand-in for the Java resource adapter, recording what crosses it."""

    def __init__(self) -> None:
        self.prompt = _FakeJavaPrompt()
        self._prompts: dict[str, _FakeJavaPrompt] = {"ask_sum": self.prompt}
        self.listed_tools: list[str] = []
        self.listed_prompts: list[str] = []
        self.lookups: list[tuple[str, str]] = []
        self.invocations: list[tuple[str, str, dict[str, Any]]] = []
        self.formatted: list[tuple[str, dict[str, str]]] = []

    def listMCPServerTools(self, server_name: str) -> list[dict[str, Any]]:
        self.listed_tools.append(server_name)
        return [_ADD_TOOL]

    def listMCPServerPrompts(self, server_name: str) -> list[dict[str, Any]]:
        self.listed_prompts.append(server_name)
        return [
            {"name": name, "description": prompt.description}
            for name, prompt in self._prompts.items()
        ]

    def getResource(self, name: str, resource_type: str) -> Any:
        self.lookups.append((name, resource_type))
        return self._prompts[name]

    def invokeResourceTool(
        self, name: str, resource_type: str, arguments: dict[str, Any]
    ) -> dict[str, Any]:
        self.invocations.append((name, resource_type, arguments))
        return {
            "__flink_agents_tool_result__": "response",
            "metadata": {"server": "java_mcp"},
            "success": True,
            "error": None,
            "execution_time_ms": 7,
            "tool_name": name,
            "blocks": [{"type": "text", "text": str(arguments["a"] + arguments["b"])}],
        }

    def formatPromptMessages(
        self, prompt: Any, role_value: str, variables: dict[str, str]
    ) -> list[dict[str, Any]]:
        self.formatted.append((role_value, variables))
        return [
            {
                "role": role_value,
                "blocks": [{"type": "text", "text": prompt.formatString(variables)}],
            }
        ]


def _java_mcp_provider(name: str) -> JavaResourceProvider:
    """Declare a YAML ``type: java`` MCP server, as Python load_yaml does."""
    return JavaResourceProvider.get(
        name,
        JavaResourceDescriptor(
            clazz="org.apache.flink.agents.integrations.mcp.MCPServer"
        ),
        ResourceType.MCP_SERVER,
    )


def _cache_with_java_server(bridge: _FakeJavaBridge) -> ResourceCache:
    """Build a cache whose only declaration is a YAML ``type: java`` MCP server."""
    cache = ResourceCache(
        {ResourceType.MCP_SERVER: {"java_mcp": _java_mcp_provider("java_mcp")}}
    )
    cache.set_java_resource_adapter(bridge)
    return cache


def test_java_declaration_becomes_a_server_wrapper() -> None:
    cache = _cache_with_java_server(_FakeJavaBridge())

    server = cache.get_resource("java_mcp", ResourceType.MCP_SERVER)

    assert isinstance(server, JavaMCPServer)
    assert server.name == "java_mcp"


def test_discovery_registers_the_advertised_tools_and_prompts() -> None:
    bridge = _FakeJavaBridge()
    cache = _cache_with_java_server(bridge)

    discover_mcp_resources(cache)

    assert bridge.listed_tools == ["java_mcp"]
    assert bridge.listed_prompts == ["java_mcp"]
    # has_resource now answers for Java-owned names, because they are registered
    # here instead of being resolved lazily through a Java-only fallback.
    assert cache.has_resource("java_add", ResourceType.TOOL)
    assert cache.has_resource("ask_sum", ResourceType.PROMPT)

    tool = cache.get_resource("java_add", ResourceType.TOOL)
    assert isinstance(tool, JavaTool)
    assert tool.metadata.description == "Add two numbers"
    assert tool.metadata.args_schema == {
        "type": "object",
        "properties": {"a": {"type": "integer"}},
    }

    prompt = cache.get_resource("ask_sum", ResourceType.PROMPT)
    assert isinstance(prompt, JavaPrompt)
    # The wrapper pairs each advertised name with the instance Java holds, so
    # formatting does not need to look the prompt up again by name.
    assert bridge.lookups == [("ask_sum", "prompt")]


def test_discovered_tool_executes_in_java() -> None:
    bridge = _FakeJavaBridge()
    cache = _cache_with_java_server(bridge)
    discover_mcp_resources(cache)

    response = cache.get_resource("java_add", ResourceType.TOOL).call(a=1, b=2)

    assert bridge.invocations == [("java_add", "tool", {"a": 1, "b": 2})]
    assert response.is_success()
    assert response.execution_time_ms == 7
    assert response.to_result_block("call-1").text == "3"


def test_discovered_prompt_formats_through_the_bridge() -> None:
    bridge = _FakeJavaBridge()
    cache = _cache_with_java_server(bridge)
    discover_mcp_resources(cache)

    prompt = cache.get_resource("ask_sum", ResourceType.PROMPT)

    assert prompt.format_string(a="3", b="4") == "Can you sum 3 and 4?"
    messages = prompt.format_messages(MessageRole.USER, {"a": "5", "b": "6"})

    assert bridge.formatted == [("user", {"a": "5", "b": "6"})]
    assert [message.role for message in messages] == [MessageRole.USER]
    assert messages[0].text == "Can you sum 5 and 6?"


def test_closing_the_cache_leaves_the_java_instances_to_java() -> None:
    bridge = _FakeJavaBridge()
    cache = _cache_with_java_server(bridge)
    discover_mcp_resources(cache)

    cache.close()

    # Java owns the server and everything it advertises. Closing the Python scope
    # must not reach through the wrapper and close Java's prompt, which would also
    # close the server each wrapper shares.
    assert bridge.prompt.closes == 0


def test_unknown_name_is_a_plain_miss() -> None:
    cache = _cache_with_java_server(_FakeJavaBridge())

    with pytest.raises(KeyError) as exc_info:
        cache.get_resource("missing", ResourceType.TOOL)

    # No bridge hint: a Java server's tools are registered at startup, so a miss
    # is an ordinary miss for both languages.
    assert str(exc_info.value) == (
        "\"Resource not found: 'missing' of type ResourceType.TOOL\""
    )


def test_discovery_without_a_bridge_names_the_java_runtime() -> None:
    cache = ResourceCache(
        {ResourceType.MCP_SERVER: {"java_mcp": _java_mcp_provider("java_mcp")}}
    )

    with pytest.raises(RuntimeError) as exc_info:
        discover_mcp_resources(cache)

    # A standalone Python runtime cannot host a Java server, and saying so is the
    # point: the generic "server is unreachable" hint would send the reader
    # looking for a network problem that does not exist.
    assert "standalone Python runtime" in str(exc_info.value.__cause__)
    assert "java_mcp" in str(exc_info.value.__cause__)


def test_bridge_without_the_listing_method_names_the_java_runtime() -> None:
    cache = ResourceCache(
        {ResourceType.MCP_SERVER: {"java_mcp": _java_mcp_provider("java_mcp")}}
    )
    # A bridge that exists but predates the listing methods still cannot host a
    # Java MCP server, and says so instead of leaking an AttributeError.
    cache.set_java_resource_adapter(object())

    with pytest.raises(RuntimeError) as exc_info:
        discover_mcp_resources(cache)

    assert "standalone Python runtime" in str(exc_info.value.__cause__)


def test_name_advertised_by_two_java_servers_is_rejected() -> None:
    cache = ResourceCache(
        {
            ResourceType.MCP_SERVER: {
                "java_mcp_a": _java_mcp_provider("java_mcp_a"),
                "java_mcp_b": _java_mcp_provider("java_mcp_b"),
            }
        }
    )
    cache.set_java_resource_adapter(_FakeJavaBridge())

    with pytest.raises(ValueError) as exc_info:
        discover_mcp_resources(cache)

    assert "advertised by both MCP server" in str(exc_info.value)


def test_advertised_name_that_is_already_declared_is_rejected() -> None:
    cache = _cache_with_java_server(_FakeJavaBridge())
    cache.put(
        "java_add",
        ResourceType.TOOL,
        JavaTool(
            metadata=ToolMetadata(name="java_add", description="local", args_schema={}),
        ),
    )

    with pytest.raises(ValueError) as exc_info:
        discover_mcp_resources(cache)

    assert "already declared on the agent" in str(exc_info.value)
