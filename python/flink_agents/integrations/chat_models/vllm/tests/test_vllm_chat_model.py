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
from unittest.mock import MagicMock

import pytest
from pydantic import BaseModel

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.chat_models.chat_model import NativeStructuredOutputSupport
from flink_agents.api.tools.tool import Tool, ToolMetadata
from flink_agents.integrations.chat_models.openai.openai_chat_model import (
    OpenAIChatModelConnection,
)
from flink_agents.integrations.chat_models.vllm.vllm_chat_model import (
    DEFAULT_VLLM_API_BASE_URL,
    DEFAULT_VLLM_API_KEY,
    VLLMChatModelConnection,
    VLLMChatModelSetup,
)


def test_connection_defaults_to_local_vllm_server() -> None:
    connection = VLLMChatModelConnection()
    assert isinstance(connection, OpenAIChatModelConnection)
    assert connection.api_base_url == DEFAULT_VLLM_API_BASE_URL
    assert connection.api_key == DEFAULT_VLLM_API_KEY


def test_connection_honors_explicit_arguments() -> None:
    connection = VLLMChatModelConnection(
        api_key="secret-key",
        api_base_url="http://vllm-host:8000/v1",
        timeout=30.0,
        max_retries=1,
    )
    assert connection.api_key == "secret-key"
    assert connection.api_base_url == "http://vllm-host:8000/v1"
    assert connection.timeout == 30.0
    assert connection.max_retries == 1


def test_setup_requires_model() -> None:
    with pytest.raises(ValueError, match="model"):
        VLLMChatModelSetup(connection="vllm")


def test_connection_defaults_whitespace_only_arguments() -> None:
    # Semantic parity with the Java connection, which treats blank values as absent.
    connection = VLLMChatModelConnection(api_key=" ", api_base_url="  ")
    assert connection.api_key == DEFAULT_VLLM_API_KEY
    assert connection.api_base_url == DEFAULT_VLLM_API_BASE_URL


def test_setup_rejects_whitespace_only_model() -> None:
    with pytest.raises(ValueError, match="model"):
        VLLMChatModelSetup(connection="vllm", model=" ")


def test_setup_rejects_empty_model() -> None:
    with pytest.raises(ValueError, match="model"):
        VLLMChatModelSetup(connection="vllm", model="")


class _Person(BaseModel):
    """A representative BaseModel output schema."""

    name: str
    age: int


class _Tally(BaseModel):
    """A schema carrying a map, which vLLM's guided decoding can enforce."""

    counts: dict[str, int]


@pytest.mark.parametrize(
    ("model", "expected"),
    [
        ("Qwen/Qwen2.5-7B-Instruct", NativeStructuredOutputSupport.NATIVE_RECOMMENDED),
        (
            "meta-llama/Llama-3.1-8B-Instruct",
            NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
        ),
        (None, NativeStructuredOutputSupport.FEASIBLE),
        (" ", NativeStructuredOutputSupport.FEASIBLE),
    ],
)
def test_query_follows_served_model(
    model: str | None, expected: NativeStructuredOutputSupport
) -> None:
    connection = VLLMChatModelConnection()
    assert (
        connection.supports_native_structured_output(
            OutputSchema(output_schema=_Person), [], {"model": model}
        )
        is expected
    )


def _connection_with_mock_client() -> tuple[VLLMChatModelConnection, MagicMock]:
    connection = VLLMChatModelConnection()
    mock_client = MagicMock()
    mock_message = MagicMock()
    mock_message.role = "assistant"
    mock_message.content = "ok"
    mock_message.tool_calls = None
    mock_message.refusal = None
    mock_client.chat.completions.create.return_value.choices = [
        MagicMock(message=mock_message, finish_reason="stop")
    ]
    mock_client.chat.completions.create.return_value.usage = None
    mock_client.chat.completions.create.return_value.id = "response-id"
    connection._client = mock_client
    return connection, mock_client


def test_native_response_format_applied_for_qwen_model() -> None:
    connection, mock_client = _connection_with_mock_client()

    connection.chat(
        [ChatMessage.of(MessageRole.USER, "hi")],
        model="Qwen/Qwen2.5-7B-Instruct",
        output_schema=OutputSchema(output_schema=_Person),
    )

    kwargs = mock_client.chat.completions.create.call_args.kwargs
    assert "response_format" in kwargs
    assert kwargs["response_format"]["type"] == "json_schema"


def test_map_schema_is_sent_natively_with_its_value_type() -> None:
    # OpenAI keeps a map off the native path because strict mode rejects it. vLLM
    # does not apply strict mode, so the map is sent and keeps its value type.
    connection, mock_client = _connection_with_mock_client()
    schema = OutputSchema(output_schema=_Tally)
    model = "Qwen/Qwen2.5-7B-Instruct"

    assert (
        connection.supports_native_structured_output(schema, [], {"model": model})
        is NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    )

    connection.chat(
        [ChatMessage.of(MessageRole.USER, "hi")], model=model, output_schema=schema
    )

    kwargs = mock_client.chat.completions.create.call_args.kwargs
    sent = kwargs["response_format"]["json_schema"]["schema"]
    assert sent["properties"]["counts"]["additionalProperties"] == {"type": "integer"}


def test_capability_override_shapes_only_the_query() -> None:
    # A blank model is the one input the vLLM capability check declines. The query
    # reports it FEASIBLE, and the request still carries the schema it was handed.
    connection, mock_client = _connection_with_mock_client()
    schema = OutputSchema(output_schema=_Person)

    assert (
        connection.supports_native_structured_output(schema, [], {"model": " "})
        is NativeStructuredOutputSupport.FEASIBLE
    )

    connection.chat(
        [ChatMessage.of(MessageRole.USER, "hi")], model=" ", output_schema=schema
    )

    kwargs = mock_client.chat.completions.create.call_args.kwargs
    assert kwargs["response_format"]["type"] == "json_schema"


def test_setup_carries_served_model_name() -> None:
    setup = VLLMChatModelSetup(
        connection="vllm",
        model="Qwen/Qwen2.5-7B-Instruct",
        temperature=0.3,
        max_completion_tokens=512,
    )
    kwargs = setup.model_kwargs
    assert kwargs["model"] == "Qwen/Qwen2.5-7B-Instruct"
    assert kwargs["temperature"] == 0.3
    assert kwargs["max_completion_tokens"] == 512


def test_vllm_defaults_ignore_openai_environment(monkeypatch) -> None:
    monkeypatch.setenv("OPENAI_API_KEY", "not-for-vllm")
    monkeypatch.setenv("OPENAI_API_BASE_URL", "http://elsewhere.example")
    conn = VLLMChatModelConnection(api_key=None, api_base_url=" ")
    assert conn.api_key == DEFAULT_VLLM_API_KEY
    assert conn.api_base_url == DEFAULT_VLLM_API_BASE_URL
    assert conn.max_retries == 3
    assert conn.timeout == 60.0


@pytest.mark.parametrize(
    "key", ["model", "unknown", "max_retries", "timeout", "api_key"]
)
def test_invalid_connection_parameters(key) -> None:
    with pytest.raises(ValueError, match=key):
        VLLMChatModelConnection(**{key: -1})


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("top_p", 0),
        ("top_p", 1.1),
        ("store", False),
        ("logprobs", True),
        ("top_logprobs", 1),
        ("parallel_tool_calls", "maybe"),
    ],
)
def test_invalid_setup_parameters(key, value) -> None:
    with pytest.raises(ValueError, match=key):
        VLLMChatModelSetup(connection="conn", model="served", **{key: value})


def test_vllm_omits_openai_defaults_and_validates_overrides() -> None:
    conn, client = _connection_with_mock_client()
    setup = VLLMChatModelSetup(
        connection="conn",
        model="gpt-6-luna",
        additional_kwargs={"top_p": "0.7", "parallel_tool_calls": "false"},
    )
    setup._resolved_connection = conn
    tool = MagicMock(spec=Tool)
    tool.metadata = ToolMetadata(
        name="echo",
        description="Test tool",
        args_schema={"type": "object", "properties": {}},
    )
    setup.chat([ChatMessage.user("hi")], tools=[tool])
    sent = client.chat.completions.create.call_args.kwargs
    assert "store" not in sent
    assert "reasoning_effort" not in sent
    assert sent["top_p"] == 0.7
    assert sent["parallel_tool_calls"] is False
    setup.chat([ChatMessage.user("hi")], tools=[], top_p=1)
    sent = client.chat.completions.create.call_args.kwargs
    assert "parallel_tool_calls" not in sent
    assert sent["top_p"] == 1.0
    with pytest.raises(ValueError, match="top_p"):
        setup.chat([ChatMessage.user("hi")], tools=[], top_p=0)
    with pytest.raises(ValueError, match="additional_kwargs"):
        setup.chat([ChatMessage.user("hi")], tools=[], additional_kwargs={"top_p": 1})
    assert (
        VLLMChatModelSetup.model_validate(setup.model_dump()).model_kwargs
        == setup.model_kwargs
    )
