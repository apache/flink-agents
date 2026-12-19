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
from anthropic import transform_schema
from anthropic.types import Message, TextBlock, ToolUseBlock, Usage
from pydantic import BaseModel, ConfigDict
from pyflink.common.typeinfo import Types

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.chat_models.chat_model import NativeStructuredOutputSupport
from flink_agents.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agents.integrations.chat_models.anthropic.anthropic_chat_model import (
    AnthropicChatModelConnection,
)


def _connection() -> AnthropicChatModelConnection:
    return AnthropicChatModelConnection(api_key="dummy")


def _connection_returning(message: Message) -> AnthropicChatModelConnection:
    connection = _connection()
    client = MagicMock()
    client.messages.create.return_value = message
    connection._client = client
    return connection


def _usage() -> Usage:
    return Usage(input_tokens=1, output_tokens=1)


def test_tool_use_response_without_leading_text() -> None:
    # When the model calls a tool it commonly returns only a tool_use block, so
    # content[0] is not a text block. Parsing must not assume content[0].text.
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="tool_use",
        content=[
            ToolUseBlock(type="tool_use", id="t1", name="add", input={"a": 1, "b": 2})
        ],
        usage=_usage(),
    )
    response = _connection_returning(message).chat(
        [ChatMessage.of(MessageRole.USER, "add 1 and 2")], model=message.model
    )
    assert response.text == ""
    assert len(response.tool_calls) == 1
    assert response.tool_calls[0].name == "add"


def test_tool_use_response_keeps_leading_text() -> None:
    # A tool_use response may be preceded by a text block; that text is kept.
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="tool_use",
        content=[
            TextBlock(type="text", text="Let me add those."),
            ToolUseBlock(type="tool_use", id="t1", name="add", input={"a": 1, "b": 2}),
        ],
        usage=_usage(),
    )
    response = _connection_returning(message).chat(
        [ChatMessage.of(MessageRole.USER, "add 1 and 2")], model=message.model
    )
    assert response.text == "Let me add those."
    assert len(response.tool_calls) == 1


def test_plain_text_response() -> None:
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="end_turn",
        content=[TextBlock(type="text", text="Hello!")],
        usage=_usage(),
    )
    response = _connection_returning(message).chat(
        [ChatMessage.of(MessageRole.USER, "hi")], model=message.model
    )
    assert response.text == "Hello!"


def test_plain_text_response_keeps_token_usage() -> None:
    # Token usage must survive on non-tool_use responses too: the common
    # end_turn path previously dropped extra_args entirely, so promptTokens /
    # completionTokens never reached the token metrics recording.
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="end_turn",
        content=[TextBlock(type="text", text="Hello!")],
        usage=Usage(input_tokens=7, output_tokens=3),
    )
    response = _connection_returning(message).chat(
        [ChatMessage.of(MessageRole.USER, "hi")],
        model="claude-sonnet-4-5",
    )
    assert response.model == "claude-sonnet-4-5"
    assert response.usage.prompt_tokens == 7
    assert response.usage.completion_tokens == 3


@pytest.mark.parametrize(
    ("stop_reason", "finish_reason"),
    [("max_tokens", "length"), ("end_turn", "end_turn")],
)
def test_response_records_finish_reason(stop_reason: str, finish_reason: str) -> None:
    """The shared action receives the canonical truncation reason from Anthropic."""
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason=stop_reason,
        content=[TextBlock(type="text", text="Hello!")],
        usage=_usage(),
    )

    response = _connection_returning(message).chat(
        [ChatMessage.of(role=MessageRole.USER, content="hi")], model=message.model
    )

    assert response.finish_reason == finish_reason


def test_response_omits_finish_reason_when_absent() -> None:
    """A response without a provider stop reason keeps the existing metadata shape."""
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason=None,
        content=[TextBlock(type="text", text="Hello!")],
        usage=_usage(),
    )

    response = _connection_returning(message).chat(
        [ChatMessage.of(role=MessageRole.USER, content="hi")], model=message.model
    )

    assert response.finish_reason is None


def test_tool_use_response_keeps_token_usage() -> None:
    # Regression guard for the tool_use path, which already carried usage.
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="tool_use",
        content=[
            ToolUseBlock(type="tool_use", id="t1", name="add", input={"a": 1, "b": 2})
        ],
        usage=Usage(input_tokens=7, output_tokens=3),
    )
    response = _connection_returning(message).chat(
        [ChatMessage.of(MessageRole.USER, "add 1 and 2")],
        model="claude-sonnet-4-5",
    )
    assert response.usage.prompt_tokens == 7
    assert response.usage.completion_tokens == 3


# ---------------------------------------------------------------------------------
# Native structured output
# ---------------------------------------------------------------------------------


class _Answer(BaseModel):
    """A representative BaseModel output schema."""

    verdict: str


class _Unrenderable(BaseModel):
    """A schema carrying a member that no JSON Schema can express."""

    cb: Callable[[int], int]


class _FieldLess(BaseModel):
    """A schema declaring no fields, so it constrains nothing."""


class _NestsFieldLess(BaseModel):
    """A field-less schema one level down, reached through a ``$ref``."""

    inner: _FieldLess


class _MapsToFieldLess(BaseModel):
    """A field-less schema reached through a map's ``additionalProperties``."""

    m: Dict[str, _FieldLess]


class _Labelled(BaseModel):
    """A schema whose only member is a map, which the renderer closes empty."""

    labels: Dict[str, str]


class _AllowsExtra(BaseModel):
    """A schema admitting undeclared keys at its root, which the renderer closes."""

    model_config = ConfigDict(extra="allow")

    verdict: str


# A model the provider documents native structured-output support for.
_CAPABLE_MODEL = "claude-sonnet-4-5"

# A model the provider does not document native structured-output support for,
# predating the cutoff.
_INCAPABLE_MODEL = "claude-sonnet-4-20250514"

# The models the provider documents native structured-output support for, in the order
# the connection lists them: the exact-matched names first, then the prefix-matched
# aliases. The names are written out here rather than read from the connection, so that
# a name mistyped there is a disagreement between two lists rather than a value both
# sides share.
_CAPABLE_MODELS = [
    "claude-opus-4-6",
    "claude-opus-4-7",
    "claude-opus-4-8",
    "claude-opus-5",
    "claude-sonnet-4-6",
    "claude-sonnet-5",
    "claude-fable-5",
    "claude-mythos-5",
    "claude-mythos-preview",
    "claude-opus-4-5",
    "claude-sonnet-4-5",
    "claude-haiku-4-5",
]

# Names that must not be treated as capable. claude-opus-4-1-20250805 and claude-opus-4
# are the reason the alias prefixes retain their minor version: truncating
# claude-opus-4-5 to claude-opus-4 would admit both.
_INCAPABLE_MODELS = [
    "claude-opus-4-1-20250805",
    "claude-opus-4",
    "claude-sonnet-4-20250514",
    "claude-3-5-sonnet-latest",
    "",
    None,
]


def _request_kwargs(**chat_kwargs: Any) -> Dict[str, Any]:
    """The keyword arguments the connection passed to ``messages.create``."""
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="end_turn",
        content=[TextBlock(type="text", text='{"verdict": "ok"}')],
        usage=_usage(),
    )
    connection = _connection_returning(message)
    connection.chat([ChatMessage.of(MessageRole.USER, "hi")], **chat_kwargs)
    return connection.client.messages.create.call_args.kwargs


def test_direct_requests_forward_effort_without_setup_validation() -> None:
    sent = _request_kwargs(model=_CAPABLE_MODEL, max_tokens=32, effort="custom")
    assert sent["output_config"] == {"effort": "custom"}


def test_native_output_config_applied() -> None:
    output_config = _request_kwargs(
        model=_CAPABLE_MODEL, output_schema=OutputSchema(output_schema=_Answer)
    )["output_config"]

    # Asserting the property name rather than mere presence: a config derived from the
    # wrong schema, or from an empty placeholder, would also be present.
    assert output_config["format"]["type"] == "json_schema"
    assert set(output_config["format"]["schema"]["properties"]) == {"verdict"}


def test_unrenderable_schema_raises_naming_the_model() -> None:
    with pytest.raises(TypeError, match="_Unrenderable cannot be rendered"):
        _request_kwargs(
            model=_CAPABLE_MODEL,
            output_schema=OutputSchema(output_schema=_Unrenderable),
        )


@pytest.mark.parametrize("schema", [_FieldLess, _NestsFieldLess])
def test_field_less_schema_is_accepted_and_sent_whole(schema) -> None:
    # A schema declaring no fields renders, so the provider decides on it, not this
    # connection. The document reaches the request exactly as rendered rather than
    # being refused here. The nested case carries the field-less model below the root,
    # so the assertion covers the whole document rather than only its top level.
    output_config = _request_kwargs(
        model=_CAPABLE_MODEL, output_schema=OutputSchema(output_schema=schema)
    )["output_config"]

    assert output_config["format"]["schema"] == transform_schema(schema)


@pytest.mark.parametrize("schema", [_Labelled, _MapsToFieldLess, _AllowsExtra])
def test_schema_admitting_undeclared_keys_keeps_the_prompt_path(schema) -> None:
    # The renderer closes every object, so a map would reach the provider as an object
    # with no properties and come back empty, and an open model would lose its extra
    # keys, with no error either way. No output_config is sent, and the query answers
    # INFEASIBLE in step, which fails a NATIVE policy before the call is made.
    assert (
        _connection().supports_native_structured_output(
            OutputSchema(output_schema=schema), [], {"model": _CAPABLE_MODEL}
        )
        is NativeStructuredOutputSupport.INFEASIBLE
    )

    assert "output_config" not in _request_kwargs(
        model=_CAPABLE_MODEL, output_schema=OutputSchema(output_schema=schema)
    )


def test_unlisted_model_answers_feasible_and_still_carries_the_schema() -> None:
    # Folding capability into feasibility would report INFEASIBLE, which a NATIVE policy
    # cannot overrule; folding it into the request would drop a schema that policy chose
    # to send. The request carries what a listed model's request carries, not a weaker
    # form.
    schema = OutputSchema(output_schema=_Answer)

    assert _support_for(_INCAPABLE_MODEL) is NativeStructuredOutputSupport.FEASIBLE
    assert (
        _request_kwargs(model=_INCAPABLE_MODEL, output_schema=schema)["output_config"]
        == _request_kwargs(model=_CAPABLE_MODEL, output_schema=schema)["output_config"]
    )


def test_native_output_config_not_applied_without_schema() -> None:
    assert "output_config" not in _request_kwargs(
        model=_CAPABLE_MODEL, output_schema=None
    )


def test_native_output_config_not_applied_for_row_type_info() -> None:
    # A RowTypeInfo schema has no native translation and must keep the
    # prompt-engineering fallback rather than failing.
    row_type = Types.ROW_NAMED(["verdict"], [Types.STRING()])
    assert "output_config" not in _request_kwargs(
        model=_CAPABLE_MODEL, output_schema=OutputSchema(output_schema=row_type)
    )


def test_caller_output_config_wins_over_schema() -> None:
    caller_config = {"format": {"type": "json_schema", "schema": {"type": "object"}}}

    sent = _request_kwargs(
        model=_CAPABLE_MODEL,
        output_schema=OutputSchema(output_schema=_Answer),
        output_config=caller_config,
    )["output_config"]

    assert sent == caller_config


def test_caller_output_config_wins_over_a_schema_that_cannot_be_rendered() -> None:
    # The schema is rendered only when this branch will actually send the result. A
    # render placed before the caller's value is honoured would refuse a request the
    # caller had already steered away from the derived config, on the strength of a
    # schema nothing was going to use.
    caller_config = {"format": {"type": "json_schema", "schema": {"type": "object"}}}

    sent = _request_kwargs(
        model=_CAPABLE_MODEL,
        output_schema=OutputSchema(output_schema=_Unrenderable),
        output_config=caller_config,
    )["output_config"]

    assert sent == caller_config


def _support_for(
    model: str | None,
    connection: AnthropicChatModelConnection | None = None,
) -> NativeStructuredOutputSupport:
    """The query's answer for a translatable schema on ``model``."""
    conn = connection if connection is not None else _connection()
    return conn.supports_native_structured_output(
        OutputSchema(output_schema=_Answer), [], {"model": model}
    )


@pytest.mark.parametrize("model", _CAPABLE_MODELS)
def test_query_recommends_native_for_capable_models(model) -> None:
    assert _support_for(model) is NativeStructuredOutputSupport.NATIVE_RECOMMENDED


@pytest.mark.parametrize("model", _INCAPABLE_MODELS)
def test_query_reports_incapable_models_feasible(model) -> None:
    # The schema is translatable, so the request is not infeasible: capability is
    # advisory and kept out of the binding half of the answer.
    assert _support_for(model) is NativeStructuredOutputSupport.FEASIBLE


def test_alias_prefix_matches_dated_snapshot() -> None:
    # The three 4.5-generation names are aliases, so a request may carry the dated
    # snapshot instead. Turning the prefixes into exact matches would still satisfy
    # the capable-models test above.
    assert (
        _support_for("claude-sonnet-4-5-20250929")
        is NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    )


def test_alias_prefix_does_not_match_longer_minor_version() -> None:
    # A dated snapshot continues the alias with a "-" separator. A name that extends
    # the alias without one is a different minor version, whose capability is not the
    # alias's to answer for.
    assert _support_for("claude-sonnet-4-50") is NativeStructuredOutputSupport.FEASIBLE


def test_query_reads_no_instance_state() -> None:
    # __new__ skips __init__, so no field is set and no client exists. A query reading
    # instance state would raise here instead of answering for its arguments.
    bare = AnthropicChatModelConnection.__new__(AnthropicChatModelConnection)

    assert (
        _support_for(_CAPABLE_MODEL, bare)
        is NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    )
    assert (
        _support_for(_INCAPABLE_MODEL, bare) is NativeStructuredOutputSupport.FEASIBLE
    )


class _AddArgs(BaseModel):
    a: int


class _StubTool(Tool):
    """Minimal tool stub; only its presence in the tools list matters."""

    @classmethod
    def tool_type(cls) -> ToolType:
        return ToolType.FUNCTION

    def call(self, *args: Any, **kwargs: Any) -> None:
        return None


def _judging_connection() -> tuple[AnthropicChatModelConnection, list]:
    """A connection recording every model it judges for capability.

    Subclassing keeps the predicate itself under test rather than standing a stub in
    for it: the override notes what it was asked about and delegates to the real one.
    """
    judged: list = []

    class _JudgingConnection(AnthropicChatModelConnection):
        def _model_supports_native_structured_output(
            self, effective_model: str | None
        ) -> bool:
            judged.append(effective_model)
            return super()._model_supports_native_structured_output(effective_model)

    connection = _JudgingConnection(api_key="dummy")
    client = MagicMock()
    client.messages.create.return_value = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="end_turn",
        content=[TextBlock(type="text", text="ok")],
        usage=_usage(),
    )
    connection._client = client
    return connection, judged


@pytest.mark.parametrize(
    "model_kwargs",
    [{"model": _CAPABLE_MODEL}, {"model": _INCAPABLE_MODEL}, {}],
    ids=["capable", "incapable", "absent"],
)
def test_query_judges_the_model_the_request_is_issued_against(
    model_kwargs: Dict[str, Any],
) -> None:
    """The query asks about exactly the model the request names.

    The capability query and the request must use the same model parameter.
    """
    connection, judged = _judging_connection()
    schema = OutputSchema(output_schema=_Answer)

    connection.supports_native_structured_output(schema, [], model_kwargs)
    if "model" not in model_kwargs:
        assert judged == [None]
        with pytest.raises(ValueError, match="model"):
            connection.chat([ChatMessage.user("hi")], output_schema=schema)
        connection.client.messages.create.assert_not_called()
        return
    connection.chat(
        [ChatMessage.of(role=MessageRole.USER, content="hi")],
        output_schema=schema,
        **model_kwargs,
    )

    sent = connection.client.messages.create.call_args.kwargs
    assert judged[0] == sent.get("model")


_CALLER_OUTPUT_CONFIG = {
    "format": {"type": "json_schema", "schema": {"type": "object"}}
}


def test_query_agrees_with_the_native_branch() -> None:
    """The answer is INFEASIBLE exactly when no derived output_config is carried.

    Comparing the answer against what the request carries, rather than only against a
    literal, is what keeps the query and the branch from drifting in step. The schema
    form, the caller's output_config, the tools and the model's capability all move;
    the exact answer is pinned as well, so capability can only separate FEASIBLE from
    NATIVE_RECOMMENDED.
    """
    conn = _connection_returning(
        Message(
            id="m",
            model="claude",
            role="assistant",
            type="message",
            stop_reason="end_turn",
            content=[TextBlock(type="text", text='{"verdict": "ok"}')],
            usage=_usage(),
        )
    )
    tool = _StubTool(
        name="add",
        metadata=ToolMetadata(name="add", description="adds", args_schema=_AddArgs),
    )
    row_type = Types.ROW_NAMED(["name"], [Types.STRING()])

    for schema in (
        OutputSchema(output_schema=_Answer),
        OutputSchema(output_schema=_Labelled),
        OutputSchema(output_schema=row_type),
        None,
    ):
        for caller_config in (None, _CALLER_OUTPUT_CONFIG):
            for tools in (None, [], [tool]):
                for model in (_CAPABLE_MODEL, _INCAPABLE_MODEL):
                    model_kwargs: Dict[str, Any] = {"model": model}
                    if caller_config is not None:
                        model_kwargs["output_config"] = caller_config
                    support = conn.supports_native_structured_output(
                        schema, tools, model_kwargs
                    )

                    conn.chat(
                        [ChatMessage.of(role=MessageRole.USER, content="hi")],
                        tools=tools,
                        output_schema=schema,
                        **model_kwargs,
                    )

                    label = (
                        f"schema {schema}, caller_config {caller_config}, "
                        f"tools {tools}, model {model}"
                    )
                    feasible = (
                        schema is not None
                        and schema.output_schema is _Answer
                        and caller_config is None
                    )
                    if not feasible:
                        expected = NativeStructuredOutputSupport.INFEASIBLE
                    elif model == _CAPABLE_MODEL:
                        expected = NativeStructuredOutputSupport.NATIVE_RECOMMENDED
                    else:
                        expected = NativeStructuredOutputSupport.FEASIBLE
                    sent = conn.client.messages.create.call_args.kwargs
                    derived = (
                        "output_config" in sent
                        and sent["output_config"] != _CALLER_OUTPUT_CONFIG
                    )
                    assert support is expected, label
                    assert derived == (
                        support is not NativeStructuredOutputSupport.INFEASIBLE
                    ), label


def test_query_follows_the_caller_output_config() -> None:
    """A caller-supplied output_config makes an otherwise translatable schema infeasible.

    Pinning the answer itself rather than only its agreement with the branch: an
    override that dropped this term would drop it from the branch too, and the
    agreement test above would still see the two agree.
    """
    conn = _connection()
    schema = OutputSchema(output_schema=_Answer)

    assert (
        conn.supports_native_structured_output(schema, [], {"model": _CAPABLE_MODEL})
        is NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    )
    assert (
        conn.supports_native_structured_output(
            schema,
            [],
            {"model": _CAPABLE_MODEL, "output_config": _CALLER_OUTPUT_CONFIG},
        )
        is NativeStructuredOutputSupport.INFEASIBLE
    )


def test_nested_output_format_wins_without_rendering_the_schema():
    options = {"extra_body": {"output_config": _CALLER_OUTPUT_CONFIG}}
    schema = OutputSchema(output_schema=_Unrenderable)
    support = _connection().supports_native_structured_output(schema, [], options)
    assert support is NativeStructuredOutputSupport.INFEASIBLE
    sent = _request_kwargs(
        model=_CAPABLE_MODEL, output_schema=schema, effort="high", **options
    )
    assert sent["output_config"] == {**_CALLER_OUTPUT_CONFIG, "effort": "high"}
    assert "effort" not in _CALLER_OUTPUT_CONFIG


@pytest.mark.parametrize(
    "options",
    [
        {"effort": "high"},
        {"output_config": {"effort": "high"}},
        {"extra_body": {"output_config": {"effort": "high"}}},
    ],
)
def test_effort_does_not_prevent_native_output(options):
    schema = OutputSchema(output_schema=_Answer)
    kwargs = {"model": _CAPABLE_MODEL, **options}
    support = _connection().supports_native_structured_output(schema, [], kwargs)
    assert support is NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    sent = _request_kwargs(output_schema=schema, **kwargs)
    assert sent["output_config"]["effort"] == "high"
    assert "verdict" in sent["output_config"]["format"]["schema"]["properties"]
    assert "output_config" not in sent.get("extra_body", {})
    assert "effort" not in sent


def test_query_does_not_consume_the_model_kwargs() -> None:
    model_kwargs = {"model": _CAPABLE_MODEL, "output_config": _CALLER_OUTPUT_CONFIG}
    _connection().supports_native_structured_output(
        OutputSchema(output_schema=_Answer), [], model_kwargs
    )
    assert model_kwargs == {
        "model": _CAPABLE_MODEL,
        "output_config": _CALLER_OUTPUT_CONFIG,
    }


def test_feasibility_is_asked_with_the_unstripped_kwargs() -> None:
    """Ask about the original inputs, before resolving extra body parameters."""
    asked: List[Mapping[str, Any] | None] = []

    class _CapturingConnection(AnthropicChatModelConnection):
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

    connection = _CapturingConnection(api_key="dummy")
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="end_turn",
        content=[TextBlock(type="text", text='{"verdict": "ok"}')],
        usage=_usage(),
    )
    client = MagicMock()
    client.messages.create.return_value = message
    connection._client = client

    connection.chat(
        [ChatMessage.of(role=MessageRole.USER, content="hi")],
        model=_CAPABLE_MODEL,
        effort="high",
        output_schema=OutputSchema(output_schema=_Answer),
    )

    assert len(asked) == 1
    assert asked[0] is not None
    assert asked[0]["model"] == _CAPABLE_MODEL
    assert asked[0]["effort"] == "high"


def test_reasoning_and_tool_use_round_trip() -> None:
    """History replay retains native signatures, redacted data and block order."""
    from anthropic.types import RedactedThinkingBlock, ThinkingBlock

    from flink_agents.integrations.chat_models.anthropic.anthropic_chat_model import (
        convert_to_anthropic_message,
    )

    native = [
        ThinkingBlock(type="thinking", thinking="Check the inputs", signature="signed"),
        RedactedThinkingBlock(type="redacted_thinking", data="opaque"),
        ToolUseBlock(type="tool_use", id="call-1", name="add", input={"a": 1, "b": 2}),
    ]
    response = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="tool_use",
        content=native,
        usage=_usage(),
    )
    result = _connection_returning(response).chat(
        [ChatMessage.user("add")], model=response.model
    )
    restored = ChatMessage.model_validate_json(result.message.model_dump_json())
    replay = convert_to_anthropic_message(restored)
    assert result.text == ""
    assert replay["content"] == [
        block.model_dump(exclude_none=True) for block in native
    ]
