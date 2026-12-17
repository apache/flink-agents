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
import logging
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
    _SAMPLING_WARNED_PARAMS,
    AnthropicChatModelConnection,
    AnthropicChatModelSetup,
    _supports_json_prefill,
    _supports_sampling_params,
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
        [ChatMessage.of(MessageRole.USER, "add 1 and 2")]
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
        [ChatMessage.of(MessageRole.USER, "add 1 and 2")]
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
        [ChatMessage.of(MessageRole.USER, "hi")]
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
        [ChatMessage.of(role=MessageRole.USER, content="hi")]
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
        [ChatMessage.of(role=MessageRole.USER, content="hi")]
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
# predating the cutoff. It accepts a JSON prefill, so the prefill tests below that
# assert an output_config suppresses the prefill have no other reason to see it
# suppressed.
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
    # Only one channel carries output_config into the request, so a derived config
    # would replace the caller's outright and report nothing. The caller's value is
    # kept and the schema stays on the prompt-engineering fallback.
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


# ---------------------------------------------------------------------------------
# JSON prefill
# ---------------------------------------------------------------------------------

# The continuation an assistant returns after a "{" prefill, and the document it
# completes.
_CONTINUATION = '"verdict": "ok"}'
_COMPLETED = "{" + _CONTINUATION

# The models the provider documents as rejecting assistant-message prefilling, in the
# order the connection lists them. Mirroring that order keeps the two lists comparable
# side by side, so a name added to one and not the other stands out.
_PREFILL_UNSUPPORTED = [
    "claude-opus-4-6",
    "claude-opus-4-7",
    "claude-opus-4-8",
    "claude-opus-5",
    "claude-sonnet-4-6",
    "claude-sonnet-5",
    "claude-fable-5",
    "claude-mythos-5",
    "claude-mythos-preview",
]

# Names that accept a prefill. The three 4.5-generation names are the load-bearing
# ones: they are documented as structured-output capable, so folding the two rules onto
# one list would silently withdraw the prefill from exactly these models.
# claude-sonnet-4-5-20250929 is the dated snapshot behind one of those aliases, and
# claude-3-5-sonnet-latest stands for every name the list does not mention, which keeps
# the prefill because only the listed names withdraw it.
_PREFILL_SUPPORTED = [
    "claude-opus-4-5",
    "claude-sonnet-4-5",
    "claude-haiku-4-5",
    "claude-sonnet-4-5-20250929",
    "claude-sonnet-4-20250514",
    "claude-3-5-sonnet-latest",
    "",
    None,
]


class _AddArgs(BaseModel):
    a: int


class _StubTool(Tool):
    """Minimal tool stub; only its presence in the tools list matters."""

    @classmethod
    def tool_type(cls) -> ToolType:
        return ToolType.FUNCTION

    def call(self, *args: Any, **kwargs: Any) -> None:
        return None


def _prefill_outcome(**chat_kwargs: Any) -> tuple:
    """Whether the request carried the prefill, and the content the response yielded.

    The two have to agree: a response reconstructed on any other signal than the
    decision the request was built with either prepends a stray "{" or drops a
    required one, and the response itself gives no sign of either.
    """
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="end_turn",
        content=[TextBlock(type="text", text=_CONTINUATION)],
        usage=_usage(),
    )
    connection = _connection_returning(message)
    response = connection.chat([ChatMessage.of(MessageRole.USER, "hi")], **chat_kwargs)
    sent = connection.client.messages.create.call_args.kwargs["messages"]
    return sent[-1] == {"role": "assistant", "content": "{"}, response.text


def test_json_prefill_not_applied_by_default() -> None:
    # The parameter is opt-in: it steers the model with a technique several models
    # reject outright, so a caller that does not ask for it must not get it.
    assert _prefill_outcome(model=_INCAPABLE_MODEL) == (False, _CONTINUATION)


def test_json_prefill_not_applied_when_explicitly_false() -> None:
    # The setup emits json_prefill on every call, so the key is always present and only
    # its value separates opt-in from opt-out. Detecting the parameter by presence
    # rather than by value would re-enable the prefill for every request.
    assert _prefill_outcome(model=_INCAPABLE_MODEL, json_prefill=False) == (
        False,
        _CONTINUATION,
    )


def test_json_prefill_applied_when_requested() -> None:
    # An empty tools list, rather than no tools argument: a request configured with no
    # tools still reaches the decision carrying a list, and only an emptiness test
    # rather than a None test lets the prefill through there.
    assert _prefill_outcome(model=_INCAPABLE_MODEL, json_prefill=True, tools=[]) == (
        True,
        _COMPLETED,
    )


def test_json_prefill_suppressed_by_tools() -> None:
    # The prefill forces JSON text where the model would otherwise emit tool_use blocks.
    tool = _StubTool(
        name="add",
        metadata=ToolMetadata(name="add", description="adds", args_schema=_AddArgs),
    )

    assert _prefill_outcome(
        model=_INCAPABLE_MODEL, json_prefill=True, tools=[tool]
    ) == (False, _CONTINUATION)


def test_json_prefill_suppressed_by_caller_output_config() -> None:
    assert _prefill_outcome(
        model=_INCAPABLE_MODEL,
        json_prefill=True,
        output_config={"format": {"type": "json_schema", "schema": {"type": "object"}}},
    ) == (False, _CONTINUATION)


def test_extra_body_output_config_suppresses_derived_schema_and_prefill() -> None:
    options = {
        "model": _CAPABLE_MODEL,
        "extra_body": {"output_config": _CALLER_OUTPUT_CONFIG},
    }
    schema = OutputSchema(output_schema=_Answer)
    assert (
        _connection().supports_native_structured_output(schema, [], options)
        is NativeStructuredOutputSupport.INFEASIBLE
    )
    assert _prefill_outcome(
        model=_INCAPABLE_MODEL, json_prefill=True, extra_body=options["extra_body"]
    ) == (False, _CONTINUATION)


def test_json_prefill_suppressed_by_derived_output_config() -> None:
    # The schema reaches the request as an output_config of the framework's own making,
    # which the provider documents as incompatible with prefilling just the same. The
    # model is unlisted and accepts prefilling, so the output_config is the only thing
    # suppressing it; suppression keyed on capability would keep the prefill here.
    assert _prefill_outcome(
        model=_INCAPABLE_MODEL,
        json_prefill=True,
        output_schema=OutputSchema(output_schema=_Answer),
    ) == (False, _CONTINUATION)


def test_json_prefill_applied_when_schema_falls_back() -> None:
    # Suppression keys on whether the schema reached the request, not on whether one was
    # supplied. Keying it on the schema would strip the prefill the prompt-engineering
    # fallback depends on, which is the case the prefill mainly exists for. A
    # RowTypeInfo has no native translation, so it is supplied but not sent.
    row_type = Types.ROW_NAMED(["verdict"], [Types.STRING()])
    assert _prefill_outcome(
        model=_INCAPABLE_MODEL,
        json_prefill=True,
        output_schema=OutputSchema(output_schema=row_type),
    ) == (True, _COMPLETED)


def test_json_prefill_applied_when_open_schema_falls_back() -> None:
    # A schema admitting undeclared keys is a BaseModel, so it passes every check a
    # RowTypeInfo fails, and still falls back. The prefill has to follow it there.
    assert _prefill_outcome(
        model=_INCAPABLE_MODEL,
        json_prefill=True,
        output_schema=OutputSchema(output_schema=_AllowsExtra),
    ) == (True, _COMPLETED)


def test_json_prefill_suppressed_on_prefill_unsupported_model() -> None:
    assert _prefill_outcome(model="claude-opus-4-6", json_prefill=True) == (
        False,
        _CONTINUATION,
    )


def test_json_prefill_applied_on_structured_output_capable_model() -> None:
    # The two capability rules draw different lines, and this model sits between them:
    # the provider documents structured-output support from the 4.5 generation on but
    # withdraws prefilling only from 4.6 on. Deriving the prefill rule from the
    # structured-output allowlists would strip the prefill here, where the provider
    # still accepts it.
    assert (
        _support_for("claude-sonnet-4-5")
        is NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    )

    assert _prefill_outcome(model="claude-sonnet-4-5", json_prefill=True) == (
        True,
        _COMPLETED,
    )


@pytest.mark.parametrize("json_prefill", [True, False])
def test_json_prefill_is_not_forwarded_to_the_provider(json_prefill) -> None:
    # It is a framework parameter, so the SDK would reject it as an unknown request
    # field whichever way the decision went.
    assert "json_prefill" not in _request_kwargs(
        model=_INCAPABLE_MODEL, json_prefill=json_prefill
    )


@pytest.mark.parametrize("model", _PREFILL_UNSUPPORTED)
def test_prefill_predicate_rejects_unsupported_models(model) -> None:
    assert _supports_json_prefill(model) is False


@pytest.mark.parametrize("model", _PREFILL_SUPPORTED)
def test_prefill_predicate_accepts_every_other_model(model) -> None:
    assert _supports_json_prefill(model) is True


# ---------------------------------------------------------------------------------
# Setup parameters
# ---------------------------------------------------------------------------------


def test_setup_defaults_json_prefill_to_false() -> None:
    assert (
        AnthropicChatModelSetup(connection="conn").model_kwargs["json_prefill"] is False
    )


def test_setup_honors_explicit_json_prefill() -> None:
    # Pins that the argument is read rather than the default being emitted
    # unconditionally.
    setup = AnthropicChatModelSetup(connection="conn", json_prefill=True)
    assert setup.model_kwargs["json_prefill"] is True


# The models the provider documents as rejecting a non-default sampling parameter, in
# the order the module lists them. Mirroring that order keeps the two comparable side by
# side, so a name added to one and not the other stands out.
_SAMPLING_UNSUPPORTED = [
    "claude-opus-4-7",
    "claude-opus-4-8",
    "claude-opus-5",
    "claude-sonnet-5",
    "claude-fable-5",
    "claude-mythos-5",
    "claude-mythos-preview",
]

# Names that accept sampling parameters. The two 4.6-generation names are the
# load-bearing ones: both reject a prefill, so deriving the sampling rule from the
# prefill list would strip a temperature the provider still accepts.
_SAMPLING_SUPPORTED = [
    "claude-opus-4-6",
    "claude-sonnet-4-6",
    "claude-opus-4-5",
    "claude-sonnet-4-5",
    "claude-sonnet-4-20250514",
    "claude-3-5-sonnet-latest",
    None,
]


_ABSENT = object()

# The three sampling parameters, spelled out rather than read from the module under test.
# Reading the production tuple would make a name dropped from it disappear from the comparison
# below, so the drop would go unnoticed instead of failing an assertion.
_SAMPLING_PARAM_NAMES = ("temperature", "top_p", "top_k")


def _sent_sampling(model: str, **sampling: Any) -> Dict[str, Any]:
    """Which of the sampling parameters the request reached the client with.

    Each of the three names appears in the result, mapped either to the value the client
    saw or to ``_ABSENT`` when it was dropped on the way.
    """
    message = Message(
        id="m",
        model="claude",
        role="assistant",
        type="message",
        stop_reason="end_turn",
        content=[TextBlock(type="text", text=_CONTINUATION)],
        usage=_usage(),
    )
    connection = _connection_returning(message)
    connection.chat(
        [ChatMessage.of(role=MessageRole.USER, content="hi")],
        model=model,
        **sampling,
    )
    sent = connection.client.messages.create.call_args.kwargs
    assert not set(_SAMPLING_PARAM_NAMES).intersection(sent)
    return {
        param: sent.get("extra_body", {}).get(param, _ABSENT)
        for param in _SAMPLING_PARAM_NAMES
    }


@pytest.mark.parametrize("model", _SAMPLING_UNSUPPORTED)
def test_sampling_predicate_rejects_unsupported_models(model) -> None:
    assert _supports_sampling_params(model) is False


@pytest.mark.parametrize("model", _SAMPLING_SUPPORTED)
def test_sampling_predicate_accepts_other_models(model) -> None:
    assert _supports_sampling_params(model) is True


@pytest.mark.parametrize(
    ("param", "value"), [("temperature", 0.1), ("top_p", 0.9), ("top_k", 5)]
)
def test_sampling_param_dropped_on_unsupported_model(param, value) -> None:
    assert _sent_sampling("claude-opus-4-7", **{param: value})[param] is _ABSENT


def test_sampling_params_sent_on_supported_model() -> None:
    assert _sent_sampling(
        "claude-sonnet-4-20250514", temperature=0.1, top_p=0.9, top_k=5
    ) == {"temperature": 0.1, "top_p": 0.9, "top_k": 5}


def test_each_dropped_sampling_param_is_reported_once(caplog) -> None:
    # The bookkeeping behind the warning lives for the life of the process, so a pair
    # left behind by an earlier test would suppress a warning this test has to observe.
    model = "claude-mythos-preview"
    for param in _SAMPLING_PARAM_NAMES:
        _SAMPLING_WARNED_PARAMS.discard((model, param))

    with caplog.at_level(logging.WARNING):
        _sent_sampling(model, temperature=0.1)
        _sent_sampling(model, temperature=0.1)
        _sent_sampling(model, top_p=0.9)

    # The repeat stays silent, but a different parameter is a different fact about the
    # request and has to be reported on its own.
    warnings = [record.getMessage() for record in caplog.records]
    assert len(warnings) == 2
    assert "temperature" in warnings[0]
    assert "top_p" in warnings[1]


def test_sampling_and_prefill_boundaries_differ() -> None:
    # The two rules draw different lines, and this model sits between them: the provider
    # withdraws prefilling from 4.6 on but sampling parameters only from 4.7 on.
    # Deriving the sampling rule from the prefill list would drop the temperature here,
    # where the provider still accepts it.
    assert _supports_json_prefill("claude-sonnet-4-6") is False
    assert _supports_sampling_params("claude-sonnet-4-6") is True
    assert _sent_sampling("claude-sonnet-4-6", temperature=0.1)["temperature"] == 0.1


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
    connection.chat(
        [ChatMessage.of(role=MessageRole.USER, content="hi")],
        output_schema=schema,
        **model_kwargs,
    )

    sent = connection.client.messages.create.call_args.kwargs
    assert judged[0] == sent.get("model")


# A caller-supplied output_config, kept as one object so the binding test below can tell
# it apart from a derived one by identity rather than by comparing documents.
_CALLER_OUTPUT_CONFIG = {
    "format": {"type": "json_schema", "schema": {"type": "object"}}
}


def test_query_agrees_with_the_native_branch() -> None:
    """The answer is INFEASIBLE exactly when no derived output_config is carried.

    Comparing the answer against what the request carries, rather than only against a
    literal, is what keeps the query and the branch from drifting in step. The schema
    form, the caller's output_config, the tools and the model's capability all move;
    the exact answer is pinned as well, so capability can only separate FEASIBLE from
    NATIVE_RECOMMENDED. A caller-supplied config reaches the request untouched, so the
    comparison is against a *derived* config: identity separates the two, since writing
    a derived one replaces the caller's object.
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
                        and sent["output_config"] is not _CALLER_OUTPUT_CONFIG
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


def test_query_does_not_consume_the_model_kwargs() -> None:
    """Answering leaves the mapping able to build the request it answered about.

    This is the one override that reads the parameters, so a consuming implementation
    would hand the branch below it a mapping missing the key it had just read.
    """
    model_kwargs = {"model": _CAPABLE_MODEL, "output_config": _CALLER_OUTPUT_CONFIG}

    _connection().supports_native_structured_output(
        OutputSchema(output_schema=_Answer), [], model_kwargs
    )

    assert model_kwargs == {
        "model": _CAPABLE_MODEL,
        "output_config": _CALLER_OUTPUT_CONFIG,
    }


def test_feasibility_is_asked_with_the_unstripped_kwargs() -> None:
    """Feasibility sees the parameters as they arrived, not a copy ``chat`` stripped.

    ``chat`` removes ``json_prefill`` from its own mapping before the native branch
    runs. The key this override reads is not among the stripped ones today, so asking
    with the stripped copy would still answer correctly; the shape is what keeps the
    next term added here from silently reading a mapping the caller's value has already
    left.
    """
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
        json_prefill=True,
        output_schema=OutputSchema(output_schema=_Answer),
    )

    assert len(asked) == 1
    assert asked[0] is not None
    assert asked[0]["model"] == _CAPABLE_MODEL
    assert asked[0]["json_prefill"] is True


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
    result = _connection_returning(response).chat([ChatMessage.user("add")])
    restored = ChatMessage.model_validate_json(result.message.model_dump_json())
    replay = convert_to_anthropic_message(restored)
    assert result.text == ""
    assert replay["content"] == [
        block.model_dump(exclude_none=True) for block in native
    ]
