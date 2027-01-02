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
import json
import os
from unittest.mock import MagicMock, patch

import pytest
from ollama import ChatResponse as OllamaResponse
from pydantic import BaseModel

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    MessageRole,
    ReasoningBlock,
)
from flink_agentic_streams.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.e2e_tests.test_utils import require_ollama_model
from flink_agentic_streams.integrations.chat_models.ollama_chat_model import (
    OllamaChatModelConnection,
    OllamaChatModelSetup,
)
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider
from flink_agentic_streams.plan.tools.function_tool import FunctionTool
from flink_agentic_streams.runtime.resource_cache import ResourceCache

test_model = os.environ.get("OLLAMA_CHAT_MODEL", "qwen3:1.7b")


@pytest.mark.integration
def test_ollama_chat() -> None:
    require_ollama_model(test_model)
    server = OllamaChatModelConnection(host="http://localhost:11434", timeout=120.0)
    response = server.chat(
        [ChatMessage.of(MessageRole.USER, "Hello!")], model=test_model
    )
    assert response is not None
    assert str(response).strip() != ""


def add(a: int, b: int) -> int:
    """Calculate the sum of a and b.

    Parameters
    ----------
    a : int
        The first operand
    b : int
        The second operand

    Returns:
    -------
    int:
        The sum of a and b
    """
    return a + b


def get_tool(name: str, type: ResourceType) -> FunctionTool:
    return FunctionTool(func=PythonFunction.from_callable(add))


@pytest.mark.integration
def test_ollama_chat_with_tools() -> None:
    require_ollama_model(test_model)
    connection = OllamaChatModelConnection(host="http://localhost:11434", timeout=120.0)

    def get_resource(name: str, type: ResourceType) -> Resource:
        if type == ResourceType.TOOL:
            return get_tool(name=name, type=ResourceType.TOOL)
        else:
            return connection

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    llm = OllamaChatModelSetup(
        connection="ollama",
        model=test_model,
        tools=["add"],
        resource_context=mock_ctx,
    )

    llm.open()

    response = llm.chat(
        [
            ChatMessage.of(
                MessageRole.USER,
                "Could you help me calculate the sum of 1 and 2?",
            )
        ]
    )

    tool_calls = response.tool_calls
    assert len(tool_calls) == 1
    tool_call = tool_calls[0]
    assert add(**tool_call.input) == 3


class Person(BaseModel):
    """A flat output schema with one string field and one integer field."""

    name: str
    age: int


@pytest.mark.integration
def test_ollama_chat_with_output_schema() -> None:
    """Verify a BaseModel schema constrains the server response to that schema.

    Asserts schema conformance only. Ollama constrains decoding to the schema on
    the server side, so the shape of the response is guaranteed while its values
    are not; asserting the values would depend on the model's accuracy.
    """
    require_ollama_model(test_model)
    server = OllamaChatModelConnection(host="http://localhost:11434", timeout=120.0)

    response = server.chat(
        [
            ChatMessage.of(
                role=MessageRole.USER,
                content="Ada Lovelace is 36 years old. Extract the person.",
            )
        ],
        model=test_model,
        output_schema=OutputSchema(output_schema=Person),
        think=False,
    )

    payload = json.loads(response.text)
    assert {"name", "age"}.issubset(payload)

    person = Person.model_validate_json(response.text)
    assert isinstance(person.name, str)
    assert isinstance(person.age, int)


def test_model_field_roundtrip() -> None:
    """Verify `model` is preserved through pydantic dump/validate round-trip."""
    setup = OllamaChatModelSetup(
        connection="conn",
        model="original",
        think=True,
        additional_kwargs={"model": "effective", "think": None, "seed": 42},
    )
    restored = OllamaChatModelSetup.model_validate(setup.model_dump())
    assert restored.model == "effective"
    assert restored.additional_kwargs == {"seed": 42}
    assert restored.model_kwargs == setup.model_kwargs


def test_extract_think_tags() -> None:
    """Test the static method that extracts content from <think></think> tags."""
    # Test with a think tag at the beginning (most common case)
    content = "<think>First, I need to understand the question.\nThen I need to formulate an answer.</think>The answer is 42."
    cleaned, reasoning = OllamaChatModelConnection._extract_reasoning(content)
    assert cleaned == "The answer is 42."
    assert (
        reasoning
        == "First, I need to understand the question.\nThen I need to formulate an answer."
    )
    # Test with a think tag only
    content = "<think>This is just my thought process.</think>"
    cleaned, reasoning = OllamaChatModelConnection._extract_reasoning(content)
    assert cleaned == ""
    assert reasoning == "This is just my thought process."

    # Test with no think tags
    content = "| 1  | 2  |\n\n    This is a regular response without thinking tags."
    cleaned, reasoning = OllamaChatModelConnection._extract_reasoning(content)
    assert cleaned == content
    assert reasoning is None


def test_ollama_chat_with_extract_reasoning() -> None:
    """Test that extract_reasoning functionality works correctly."""
    # Return a typed provider response so absent optional fields remain None.
    mock_client = MagicMock()
    # Use a more realistic reasoning pattern at the beginning
    mock_response = OllamaResponse(
        message={
            "role": "assistant",
            "content": "<think>To answer what the meaning of life is, I should consider philosophical perspectives. The question is often associated with the number 42 from Hitchhiker's Guide to the Galaxy.</think>The meaning of life is often considered to be 42, according to the Hitchhiker's Guide to the Galaxy.",
        },
        done_reason="stop",
    )

    # Configure mock client to return our mock response
    mock_client.chat.return_value = mock_response
    # Create model with mocked client
    connection = OllamaChatModelConnection(host="http://localhost:11434")

    def get_resource(name: str, type: ResourceType) -> Resource:
        return connection

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    llm = OllamaChatModelSetup(
        connection="ollama",
        model=test_model,
        extract_reasoning=True,
        resource_context=mock_ctx,
    )

    llm.open()

    # Replace the real client with our mock client
    connection._OllamaChatModelConnection__client = mock_client

    # Call the chat method
    response = llm.chat(
        [
            ChatMessage.of(
                MessageRole.USER,
                "What's the meaning of life?",
            )
        ]
    )

    # Verify our mock was called correctly
    mock_client.chat.assert_called_once()

    # Check that the response content has been cleaned
    assert (
        response.text
        == "The meaning of life is often considered to be 42, according to the Hitchhiker's Guide to the Galaxy."
    )
    # Check that the reasoning has been extracted and stored
    reasoning = response.message.blocks[0]
    assert isinstance(reasoning, ReasoningBlock)
    assert "philosophical perspectives" in reasoning.text
    assert "Hitchhiker's Guide to the Galaxy" in reasoning.text
    assert response.finish_reason == "stop"


def test_connection_close_before_client_init_is_noop() -> None:
    """Closing before the client is lazily created does not allocate one."""
    conn = OllamaChatModelConnection(host="http://localhost:11434")
    with patch(
        "flink_agentic_streams.integrations.chat_models.ollama_chat_model.Client"
    ) as client_cls:
        conn.close()
    client_cls.assert_not_called()
    assert conn._OllamaChatModelConnection__client is None


def test_connection_close_releases_client_and_is_idempotent() -> None:
    """close() closes the underlying httpx.Client, clears it, and can repeat."""
    conn = OllamaChatModelConnection(host="http://localhost:11434")
    client = conn.client
    assert not client._client.is_closed

    conn.close()
    assert client._client.is_closed
    assert conn._OllamaChatModelConnection__client is None

    # A second close() is a no-op and does not raise.
    conn.close()
    assert conn._OllamaChatModelConnection__client is None

    # Accessing client after close() constructs a fresh open SDK client.
    reopened = conn.client
    assert reopened is not client
    assert not reopened._client.is_closed
    conn.close()
    assert reopened._client.is_closed
    assert conn._OllamaChatModelConnection__client is None


def test_connection_close_clears_client_even_if_sdk_close_raises() -> None:
    """A failure in underlying client close() propagates while still clearing __client."""
    conn = OllamaChatModelConnection(host="http://localhost:11434")
    mock_http = MagicMock()
    mock_http.close.side_effect = RuntimeError("transport close failed")
    mock_client = MagicMock(spec=["_client"])
    mock_client._client = mock_http
    conn._OllamaChatModelConnection__client = mock_client

    with pytest.raises(RuntimeError, match="transport close failed"):
        conn.close()

    mock_http.close.assert_called_once_with()
    assert conn._OllamaChatModelConnection__client is None
    # Subsequent close() does not invoke the already-failed client again.
    conn.close()
    mock_http.close.assert_called_once_with()


def test_resource_cache_close_closes_ollama_chat_connection() -> None:
    """ResourceCache.close() closes the Ollama chat client on operator shutdown."""
    descriptor = ResourceDescriptor(
        clazz=ResourceName.ChatModel.OLLAMA_CONNECTION,
        host="http://localhost:11434",
    )
    provider = PythonResourceProvider.get(
        "ollama_chat_conn", descriptor, ResourceType.CHAT_MODEL_CONNECTION
    )
    cache = ResourceCache(
        {ResourceType.CHAT_MODEL_CONNECTION: {"ollama_chat_conn": provider}}
    )
    conn = cache.get_resource("ollama_chat_conn", ResourceType.CHAT_MODEL_CONNECTION)
    assert isinstance(conn, OllamaChatModelConnection)

    client = conn.client
    assert not client._client.is_closed

    cache.close()

    assert client._client.is_closed
    assert conn._OllamaChatModelConnection__client is None
