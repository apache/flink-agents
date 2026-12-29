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
from typing import Any, Callable, Dict, List, Mapping
from unittest.mock import MagicMock

import pytest
from pydantic import BaseModel
from pyflink.common.typeinfo import Types

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.chat_models.chat_model import (
    NativeStructuredOutputSupport,
)
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.integrations.chat_models.ollama_chat_model import (
    OllamaChatModelConnection,
)
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.tools.function_tool import FunctionTool


class Person(BaseModel):
    """A representative flat BaseModel output schema."""

    name: str
    age: int


class Company(BaseModel):
    """A nested output schema, whose JSON schema carries a ``$defs`` entry."""

    name: str
    owner: Person


class Unrenderable(BaseModel):
    """A schema carrying a member that no JSON Schema can express."""

    cb: Callable[[int], int]


def _connection() -> OllamaChatModelConnection:
    """A connection whose Ollama client is a mock, so no server is contacted."""
    conn = OllamaChatModelConnection(host="http://localhost:11434")
    response = MagicMock()
    response.done_reason = "stop"
    response.message.thinking = None
    response.message.role = "assistant"
    response.message.content = "ok"
    response.message.tool_calls = None
    response.prompt_eval_count = 1
    response.eval_count = 2
    mock_client = MagicMock()
    mock_client.chat.return_value = response
    conn._OllamaChatModelConnection__client = mock_client
    return conn


def _chat_call_kwargs(conn: OllamaChatModelConnection) -> Dict[str, Any]:
    return conn.client.chat.call_args.kwargs


def _messages() -> list[ChatMessage]:
    return [ChatMessage.of(role=MessageRole.USER, content="hi")]


def test_native_applied_for_base_model() -> None:
    """A BaseModel schema reaches the request as the native ``format`` argument."""
    conn = _connection()
    conn.chat(
        _messages(), model="qwen3", output_schema=OutputSchema(output_schema=Person)
    )
    native_format = _chat_call_kwargs(conn)["format"]
    assert native_format["properties"].keys() == {"name", "age"}


def test_format_absent_without_schema() -> None:
    """A call without a schema carries no ``format``, leaving generation unconstrained."""
    conn = _connection()
    conn.chat(_messages(), model="qwen3")
    assert "format" not in _chat_call_kwargs(conn)


def test_native_not_applied_for_row_type_info() -> None:
    """A RowTypeInfo schema has no native translation and keeps the prompt fallback."""
    conn = _connection()
    row_type = Types.ROW_NAMED(["name"], [Types.STRING()])
    conn.chat(
        _messages(), model="qwen3", output_schema=OutputSchema(output_schema=row_type)
    )
    assert "format" not in _chat_call_kwargs(conn)


def test_schema_is_model_json_schema() -> None:
    """The payload is pydantic's schema verbatim, ``$defs`` and all.

    A nested schema is used because it is the shape a hand-rolled translation
    diverges on: inlining or renaming a ``$defs`` entry breaks the ``$ref`` targets
    the server resolves when it builds the grammar.
    """
    conn = _connection()
    conn.chat(
        _messages(), model="qwen3", output_schema=OutputSchema(output_schema=Company)
    )
    assert _chat_call_kwargs(conn)["format"] == Company.model_json_schema()


def test_unrenderable_schema_raises_naming_the_model() -> None:
    """A schema that cannot be rendered fails here, named, not at the provider."""
    conn = _connection()
    with pytest.raises(TypeError, match="Unrenderable cannot be rendered"):
        conn.chat(
            _messages(),
            model="qwen3",
            output_schema=OutputSchema(output_schema=Unrenderable),
        )
    conn.client.chat.assert_not_called()


def test_schema_not_passed_as_sampling_option() -> None:
    """The schema never reaches ``options``, which the server reads as sampling options.

    A schema written into the forwarded kwargs would arrive there instead of in
    ``format``, so the server would apply no grammar and report no error.
    """
    conn = _connection()
    conn.chat(
        _messages(), model="qwen3", output_schema=OutputSchema(output_schema=Person)
    )
    options = _chat_call_kwargs(conn)["options"]
    assert "format" not in options
    assert Person.model_json_schema() not in options.values()


@pytest.mark.parametrize(
    "model",
    ["qwen3", "llama3.2", "gemma3:270m", "mistral", "an-unknown-model", "", None],
)
def test_query_recommends_native_for_every_model(model: str | None) -> None:
    """Native is recommended for every model, including an absent model name.

    The capability is the server's, not the model's, so there is no model name it
    can be keyed on and none it should report merely feasible for.
    """
    conn = OllamaChatModelConnection(host="http://localhost:11434")
    assert (
        conn.supports_native_structured_output(
            OutputSchema(output_schema=Person), [], {"model": model}
        )
        is NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    )


def test_schema_accepted_not_rejected() -> None:
    """A schema with no native translation is answered, not refused.

    Rejecting is what a connection without native structured output does. This one
    has it, so a schema form it cannot translate natively falls back to the prompt
    engineering the caller already applied rather than raising.
    """
    conn = _connection()
    row_type = Types.ROW_NAMED(["name"], [Types.STRING()])
    response = conn.chat(
        _messages(), model="qwen3", output_schema=OutputSchema(output_schema=row_type)
    )
    assert response.text == "ok"


def _add(a: int, b: int) -> int:
    """Add two integers.

    Parameters
    ----------
    a : int
        first
    b : int
        second

    Returns:
    -------
    int
        sum
    """
    return a + b


def test_query_agrees_with_the_native_branch() -> None:
    """The answer matches whether the request ends up carrying a native ``format``.

    Comparing the answer against what the request carries, rather than against a
    literal, is what keeps the query and the branch from drifting in step. This
    connection recommends native for every model, so the schema form is the only thing
    that moves.
    """
    conn = _connection()
    tool = FunctionTool(func=PythonFunction.from_callable(_add))
    row_type = Types.ROW_NAMED(["name"], [Types.STRING()])
    model_kwargs = {"model": "qwen3"}

    for schema in (
        OutputSchema(output_schema=Person),
        OutputSchema(output_schema=row_type),
        None,
    ):
        for tools in (None, [], [tool]):
            support = conn.supports_native_structured_output(
                schema, tools, model_kwargs
            )

            conn.chat(_messages(), tools=tools, output_schema=schema, **model_kwargs)

            carried = "format" in _chat_call_kwargs(conn)
            expected = (
                NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                if carried
                else NativeStructuredOutputSupport.INFEASIBLE
            )
            assert support is expected, f"schema {schema}, tools {tools}"


def test_feasibility_is_asked_with_the_unstripped_kwargs() -> None:
    """Feasibility sees the parameters as they arrived, not a copy ``chat`` stripped.

    ``chat`` removes ``model`` from its own mapping before the native branch runs.
    Asked with that copy, an override reading it would answer about a request other
    than the one being built. No term of today's answer reads it, so this pins the
    shape rather than a live defect.
    """
    asked: List[Mapping[str, Any] | None] = []

    class _CapturingConnection(OllamaChatModelConnection):
        def _can_apply_native_structured_output(
            self,
            output_schema: OutputSchema | None,
            tools: List[Tool] | None,
            model_kwargs: Mapping[str, Any] | None,
        ) -> bool:
            asked.append(model_kwargs)
            return super()._can_apply_native_structured_output(
                output_schema, tools, model_kwargs
            )

    conn = _CapturingConnection(host="http://localhost:11434")
    response = MagicMock()
    response.done_reason = "stop"
    response.message.thinking = None
    response.message.role = "assistant"
    response.message.content = "ok"
    response.message.tool_calls = None
    response.prompt_eval_count = 1
    response.eval_count = 2
    mock_client = MagicMock()
    mock_client.chat.return_value = response
    conn._OllamaChatModelConnection__client = mock_client

    conn.chat(
        _messages(),
        model="qwen3",
        temperature=0.5,
        output_schema=OutputSchema(output_schema=Person),
    )

    assert len(asked) == 1
    assert asked[0] is not None
    assert asked[0]["model"] == "qwen3"
    assert asked[0]["temperature"] == 0.5
