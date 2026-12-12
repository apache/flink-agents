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
"""Java-cache fallback for tools and prompts discovered from Java MCP servers."""

from typing import Any
from unittest.mock import Mock

import pytest

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
)
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.tools.tool import Tool, ToolMetadata
from flink_agents.plan.resource.java.java_resource_wrapper import JavaPrompt, JavaTool
from flink_agents.plan.resource_provider import ResourceProvider
from flink_agents.runtime.resource_cache import ResourceCache


class _FakeJavaToolMetadata:
    def getInputSchema(self) -> str:
        return '{"type": "object", "properties": {"a": {"type": "integer"}}}'


class _FakeJavaTool:
    """Stand-in for a Java MCPTool reached through the bridge."""

    def getName(self) -> str:
        return "java_add"

    def getDescription(self) -> str:
        return "Add two numbers"

    def getMetadata(self) -> _FakeJavaToolMetadata:
        return _FakeJavaToolMetadata()


class _FakeJavaPrompt:
    """Stand-in for a Java MCPPrompt reached through the bridge."""

    def formatString(self, kwargs: dict[str, str]) -> str:
        return f"Can you sum {kwargs.get('a')} and {kwargs.get('b')}?"


class _FakeJavaBridge:
    """Stand-in for the Java ResourceAdapter reached through the bridge."""

    def __init__(self, resources: dict[tuple[str, str], Any]) -> None:
        self._resources = resources
        self.calls: list[tuple[str, str]] = []
        self.invocations: list[tuple[str, str, dict[str, Any]]] = []
        self.formatted: list[tuple[str, dict[str, str]]] = []

    def formatPromptMessages(
        self, prompt: Any, role_value: str, variables: dict[str, str]
    ) -> list[dict[str, Any]]:
        """Render a Java-owned prompt the way the Java bridge does."""
        self.formatted.append((role_value, variables))
        return [
            {
                "role": role_value,
                "blocks": [{"type": "text", "text": prompt.formatString(variables)}],
            }
        ]

    def getResource(self, name: str, resource_type: str) -> Any:
        self.calls.append((name, resource_type))
        resource = self._resources.get((name, resource_type))
        if resource is None:
            msg = f"Resource not found: '{name}' of type {resource_type}"
            raise RuntimeError(msg)
        return resource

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


class _StubConnection(BaseChatModelConnection):
    """Connection that records nothing; the test only binds tools."""

    def chat(
        self,
        messages: Any,
        tools: Any = None,
        output_schema: Any = None,
        **kwargs: Any,
    ) -> ChatResult:
        return ChatResult(message=ChatMessage.assistant("ok"))


class _ToolsOnlySetup(BaseChatModelSetup):
    """Setup whose only interesting declaration is its ``tools`` list."""

    @property
    def model_kwargs(self) -> dict[str, Any]:
        return {"model": self.model}


def _cache_with_bridge(bridge: _FakeJavaBridge) -> ResourceCache:
    cache = ResourceCache({})
    cache.set_java_resource_adapter(bridge)
    return cache


def test_tool_falls_back_to_java_cache() -> None:
    bridge = _FakeJavaBridge({("java_add", "tool"): _FakeJavaTool()})
    cache = _cache_with_bridge(bridge)

    tool = cache.get_resource("java_add", ResourceType.TOOL)

    assert isinstance(tool, JavaTool)
    assert tool.metadata.name == "java_add"
    assert tool.metadata.description == "Add two numbers"
    assert tool.metadata.args_schema == {
        "type": "object",
        "properties": {"a": {"type": "integer"}},
    }
    assert bridge.calls == [("java_add", "tool")]


def test_tool_call_executes_in_java_and_returns_its_response() -> None:
    bridge = _FakeJavaBridge({("java_add", "tool"): _FakeJavaTool()})
    cache = _cache_with_bridge(bridge)

    tool = cache.get_resource("java_add", ResourceType.TOOL)
    response = tool.call(a=1, b=2)

    assert bridge.invocations == [("java_add", "tool", {"a": 1, "b": 2})]
    assert response.is_success()
    assert response.execution_time_ms == 7
    assert response.tool_name == "java_add"
    assert response.metadata == {"server": "java_mcp"}
    assert response.to_result_block("call-1").text == "3"


def test_chat_model_binds_java_mcp_tool_by_name() -> None:
    bridge = _FakeJavaBridge({("java_add", "tool"): _FakeJavaTool()})
    connection_provider = Mock(spec=ResourceProvider)
    connection_provider.provide.return_value = _StubConnection()
    cache = ResourceCache(
        {ResourceType.CHAT_MODEL_CONNECTION: {"conn": connection_provider}}
    )
    cache.set_java_resource_adapter(bridge)

    setup = _ToolsOnlySetup(
        connection="conn",
        model="test-model",
        tools=["java_add"],
        resource_context=cache.get_resource_context(),
    )
    setup.open()

    bound = setup.tools[0]
    assert isinstance(bound, JavaTool)
    assert setup.get_tool_names() == ["java_add"]
    # Every chat-model connection builds its request payload from
    # ``to_openai_tool(metadata=tool.metadata)`` and friends, so the metadata
    # carried by the Java wrapper is exactly what the LLM sees: name,
    # description, and the schema the Java MCP server advertised.
    assert bound.metadata.description == "Add two numbers"
    assert bound.metadata.get_parameters_dict() == {
        "type": "object",
        "properties": {"a": {"type": "integer"}},
    }
    assert bound.call(a=2, b=3).get_text() == "5"


def test_tool_call_without_bridge_stays_metadata_only() -> None:
    from flink_agents.plan.resource.java.java_resource_wrapper import JavaTool

    tool = JavaTool(
        metadata=ToolMetadata(
            name="java_add", description="Add two numbers", args_schema={}
        )
    )

    with pytest.raises(NotImplementedError, match="needs to be executed through"):
        tool.call(a=1, b=2)


def test_prompt_falls_back_to_java_cache() -> None:
    bridge = _FakeJavaBridge({("sum_prompt", "prompt"): _FakeJavaPrompt()})
    cache = _cache_with_bridge(bridge)

    prompt = cache.get_resource("sum_prompt", ResourceType.PROMPT)

    assert isinstance(prompt, JavaPrompt)
    assert prompt.format_string(a="3", b="4") == "Can you sum 3 and 4?"

    # The wrapper carries the bridge, because ``format_messages`` resolves the
    # MessageRole in Java instead of in Python. Building the wrapper without an
    # adapter would fail validation here rather than at the first request.
    messages = prompt.format_messages(MessageRole.USER, {"a": "3", "b": "4"})

    assert bridge.formatted == [("user", {"a": "3", "b": "4"})]
    assert [message.role for message in messages] == [MessageRole.USER]
    assert messages[0].text == "Can you sum 3 and 4?"


def test_java_bridge_miss_raises_key_error() -> None:
    cache = _cache_with_bridge(_FakeJavaBridge({}))

    with pytest.raises(KeyError, match="Resource not found: 'missing' of type"):
        cache.get_resource("missing", ResourceType.TOOL)


def test_non_bridge_type_does_not_consult_java_cache() -> None:
    bridge = _FakeJavaBridge({("conn", "chat_model_connection"): object()})
    cache = _cache_with_bridge(bridge)

    with pytest.raises(KeyError, match="Resource not found: 'conn' of type"):
        cache.get_resource("conn", ResourceType.CHAT_MODEL_CONNECTION)
    assert bridge.calls == []


def test_without_bridge_names_the_missing_java_bridge() -> None:
    cache = ResourceCache({})

    with pytest.raises(KeyError) as exc_info:
        cache.get_resource("anything", ResourceType.TOOL)

    message = str(exc_info.value)
    assert "Resource not found: 'anything' of type ResourceType.TOOL" in message
    # A Java MCP server's tools only exist in the Java runtime, so a plain
    # Python runner must say the bridge is what is missing.
    assert "Java MCP server" in message
    assert "standalone Python runtime" in message


def test_without_bridge_non_bridge_type_stays_a_plain_miss() -> None:
    cache = ResourceCache({})

    with pytest.raises(KeyError) as exc_info:
        cache.get_resource("conn", ResourceType.CHAT_MODEL_CONNECTION)

    message = str(exc_info.value)
    assert "Resource not found: 'conn' of type" in message
    assert "Java MCP server" not in message


def test_local_declaration_shadows_java_cache() -> None:
    bridge = _FakeJavaBridge({("shared_tool", "tool"): _FakeJavaTool()})
    local = Mock(spec=Resource)
    provider = Mock(spec=ResourceProvider)
    provider.provide.return_value = local
    cache = ResourceCache({ResourceType.TOOL: {"shared_tool": provider}})
    cache.set_java_resource_adapter(bridge)

    assert cache.get_resource("shared_tool", ResourceType.TOOL) is local
    assert bridge.calls == []


def test_bridged_wrapper_is_not_cached_or_closed_locally() -> None:
    bridge = _FakeJavaBridge({("java_add", "tool"): _FakeJavaTool()})
    cache = _cache_with_bridge(bridge)

    first = cache.get_resource("java_add", ResourceType.TOOL)
    second = cache.get_resource("java_add", ResourceType.TOOL)

    # The Java cache owns the instance; each lookup goes through the bridge.
    assert bridge.calls == [("java_add", "tool"), ("java_add", "tool")]
    assert isinstance(first, Tool)
    assert isinstance(second, Tool)
    cache.close()


def test_child_scope_falls_back_to_java_cache_of_root() -> None:
    bridge = _FakeJavaBridge({("java_add", "tool"): _FakeJavaTool()})
    root = ResourceCache({})
    root.set_java_resource_adapter(bridge)
    child = ResourceCache({}, parent=root)

    tool = child.get_resource("java_add", ResourceType.TOOL)

    assert isinstance(tool, JavaTool)
    assert tool.metadata.name == "java_add"
