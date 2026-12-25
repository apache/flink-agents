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
from decimal import Decimal
from unittest.mock import MagicMock, patch
from uuid import uuid4

import pytest
from pydantic import BaseModel
from pyflink.common import Row
from pyflink.common.time import Instant
from pyflink.common.typeinfo import BasicTypeInfo, RowTypeInfo, Types

from flink_agents.api.agents.react_agent import OutputSchema, ReActAgent
from flink_agents.api.chat_message import (
    ChatMessage,
    ImageBlock,
    MessageRole,
    TextBlock,
)
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.events.chat_event import ChatRequestEvent, ChatResponseEvent
from flink_agents.api.events.event import Event
from flink_agents.api.memory_object import MemoryType
from flink_agents.api.tools.tool_response import ToolResponse
from flink_agents.api.trace import ExecutionReporter
from flink_agents.plan.actions.chat_model_action import (
    _TOOL_CALL_CONTEXT,
    _TOOL_REQUEST_EVENT_CONTEXT,
    _clean_llm_response,
    _generate_structured_output_with_report,
    _get_tool_request_event_context,
    _save_tool_request_event_context,
    _update_tool_call_context,
    process_chat_request_or_tool_response,
)
from flink_agents.runtime.tests.local_memory_object import LocalMemoryObject


def _memory() -> LocalMemoryObject:
    return LocalMemoryObject(MemoryType.SHORT_TERM, {})


def _assert_primitive(obj) -> None:
    if obj is None or isinstance(obj, bool | int | float | str | bytes):
        return
    if isinstance(obj, list):
        for item in obj:
            _assert_primitive(item)
        return
    if isinstance(obj, dict):
        for k, v in obj.items():
            assert isinstance(k, str | int | float | bool), f"non-primitive key: {k!r}"
            _assert_primitive(v)
        return
    msg = f"non-primitive value of type {type(obj).__name__}: {obj!r}"
    raise AssertionError(msg)


class _Result(BaseModel):
    result: int


def test_structured_output_preserves_original_blocks():
    message = ChatMessage.assistant(
        [
            TextBlock(text='```json\n{"result": 42}\n```'),
            ImageBlock.from_base64("image/png", "aGk="),
        ]
    )
    original_blocks = message.blocks
    parsed = _generate_structured_output_with_report(
        MagicMock(spec=ExecutionReporter),
        ChatResult(message=ChatMessage.assistant(message.blocks)),
        OutputSchema(output_schema=_Result),
    )
    assert message.blocks == original_blocks
    assert parsed == _Result(result=42)


@pytest.mark.parametrize(
    ("response", "expected"),
    [
        ('```json\n{"key": "value"}\n```', '{"key": "value"}'),
        ('```\n{"key": "value"}\n```', '{"key": "value"}'),
        ('  ```json\n{"key": "value"}\n```  ', '{"key": "value"}'),
        ('{"key": "value"}', '{"key": "value"}'),
        (
            'Here is the json: ```json {"key": "value"} ```',
            'Here is the json: ```json {"key": "value"} ```',
        ),
        ('```json\n{\n  "key": "value"\n}\n```', '{\n  "key": "value"\n}'),
    ],
)
def test_clean_llm_response(response: str, expected: str) -> None:
    assert _clean_llm_response(response) == expected


def test_update_tool_call_context_stores_primitives_and_returns_messages():
    mem = _memory()
    initial = [ChatMessage.of(MessageRole.USER, "hi")]
    added = [ChatMessage.of(MessageRole.ASSISTANT, "hello")]
    result = _update_tool_call_context(mem, uuid4(), initial, added)
    _assert_primitive(mem.get(_TOOL_CALL_CONTEXT))
    assert all(isinstance(message, ChatMessage) for message in result)
    assert [(m.role, m.text) for m in result] == [
        (MessageRole.USER, "hi"),
        (MessageRole.ASSISTANT, "hello"),
    ]


def test_tool_request_event_context_stores_primitive_only():
    mem = _memory()
    _save_tool_request_event_context(
        mem,
        uuid4(),
        uuid4(),
        "ollama",
        {"k": "v"},
        OutputSchema(output_schema=_Result),
    )
    _assert_primitive(mem.get(_TOOL_REQUEST_EVENT_CONTEXT))


def test_tool_request_event_context_round_trip():
    mem = _memory()
    event_id = uuid4()
    initial_request_id = uuid4()
    _save_tool_request_event_context(
        mem,
        event_id,
        initial_request_id,
        "ollama",
        None,
        OutputSchema(output_schema=_Result),
    )
    context = _get_tool_request_event_context(mem, event_id)
    assert context["initial_request_id"] == initial_request_id
    assert isinstance(context["initial_request_id"], type(initial_request_id))
    assert isinstance(context["output_schema"], OutputSchema)
    assert context["output_schema"].output_schema is _Result
    assert context["model"] == "ollama"


def test_get_context_none_output_schema():
    mem = _memory()
    event_id = uuid4()
    _save_tool_request_event_context(mem, event_id, uuid4(), "ollama", None, None)
    assert mem.get(_TOOL_REQUEST_EVENT_CONTEXT)[str(event_id)]["output_schema"] is None
    context = _get_tool_request_event_context(mem, event_id)
    assert context["output_schema"] is None


def test_request_event_key_match_after_normalization():
    mem = _memory()
    event_id = uuid4()
    _save_tool_request_event_context(mem, event_id, uuid4(), "ollama", None, None)
    context = _get_tool_request_event_context(mem, event_id)
    assert context != {}
    assert context["model"] == "ollama"


def test_tool_call_context_key_match_after_normalization():
    mem = _memory()
    request_id = uuid4()
    initial = [ChatMessage.of(MessageRole.USER, "hi")]
    _update_tool_call_context(mem, request_id, initial, [])
    extra = ChatMessage.tool(ToolResponse.text("result").to_result_block("call"))
    result = _update_tool_call_context(mem, request_id, None, [extra])
    assert len(result) == 2
    assert len(mem.get(_TOOL_CALL_CONTEXT)[str(request_id)]) == 2


def _parse_row(text: str, schema: RowTypeInfo) -> Row:
    return _generate_structured_output_with_report(
        MagicMock(spec=ExecutionReporter),
        ChatResult(message=ChatMessage.assistant(text)),
        OutputSchema(output_schema=schema),
    )


def test_row_uses_declared_types_and_field_order():
    schema = RowTypeInfo(
        [Types.DOUBLE(), Types.LONG(), Types.STRING(), Types.BOOLEAN(), Types.INT()],
        ["score", "qty", "label", "ready", "count"],
    )
    row = _parse_row(
        '{"extra": {"a": 1}, "qty": 7, "ready": true, "score": 4, '
        '"count": null, "label": "ok"}',
        schema,
    )
    assert isinstance(row, Row)
    assert list(row) == [4.0, 7, "ok", True, None]
    assert isinstance(row.score, float)
    assert isinstance(row.qty, int)
    assert row.ready is True


@pytest.mark.parametrize(
    ("field_type", "raw", "expected"),
    [
        (Types.BYTE(), "-128", -128),
        (Types.SHORT(), "32767", 32767),
        (Types.INT(), "-2147483648", -(2**31)),
        (Types.LONG(), "9223372036854775807", 2**63 - 1),
        (Types.BIG_INT(), str(10**30), 10**30),
        (Types.BIG_DEC(), "7", Decimal(7)),
        (Types.FLOAT(), "16777217", 16777216.0),
        (Types.STRING(), r'"\ud83d\ude00"', "😀"),
        (Types.CHAR(), '"文"', "文"),
        (Types.INSTANT(), '"1970-01-01T01:00:00+01:00"', Instant(0, 0)),
        (Types.INSTANT(), "null", None),
    ],
)
def test_row_basic_fields(field_type, raw, expected):
    row = _parse_row('{"v":' + raw + "}", RowTypeInfo([field_type], ["v"]))
    assert isinstance(row.v, type(expected))
    assert row.v == expected


@pytest.mark.parametrize(
    ("field_type", "raw"),
    [
        (Types.BYTE(), "128"),
        (Types.BYTE(), "-129"),
        (Types.SHORT(), "32768"),
        (Types.INT(), "2147483648"),
        (Types.LONG(), "-9223372036854775809"),
        (Types.LONG(), "1.0"),
        (Types.BIG_INT(), "true"),
        (Types.INT(), '"42"'),
        (Types.FLOAT(), "1e40"),
        (Types.DOUBLE(), "1e310"),
        (Types.DOUBLE(), "false"),
        (Types.BIG_DEC(), '"1.25"'),
        (Types.BOOLEAN(), "1"),
        (Types.STRING(), "2"),
        (Types.STRING(), r'"before\ud800after"'),
        (Types.CHAR(), r'"\udc00"'),
        (Types.CHAR(), '"ab"'),
        (Types.CHAR(), '"😀"'),
        (Types.INSTANT(), "7"),
        (Types.INSTANT(), '"7"'),
        (Types.INSTANT(), '"2025-02-29T00:00:00Z"'),
        (Types.INSTANT(), '"2026-01-01T00:00:00"'),
        (Types.INSTANT(), '"2026-01-01T00:00:00+00:60"'),
    ],
)
def test_row_rejects_incompatible_fields(field_type, raw):
    with pytest.raises(ValueError, match="field 'qty'"):
        _parse_row('{"qty":' + raw + "}", RowTypeInfo([field_type], ["qty"]))


@pytest.mark.parametrize("raw", ["{}", "[]", "null", '{"v":NaN}', '{"v":1} {}'])
def test_row_requires_one_object_with_all_fields(raw):
    with pytest.raises(ValueError):
        _parse_row(raw, RowTypeInfo([Types.DOUBLE()], ["v"]))


def test_decimal_and_instant_survive_chat_and_output_events():
    schema = OutputSchema(
        output_schema=RowTypeInfo([Types.BIG_DEC(), Types.INSTANT()], ["price", "time"])
    )
    restored = OutputSchema.model_validate_json(schema.model_dump_json())
    response = ChatResult(
        message=ChatMessage.assistant(
            '{"price":12345678901234567890.123400,"time":"1969-12-31T23:59:59.123456789Z"}'
        )
    )
    row = _generate_structured_output_with_report(
        MagicMock(spec=ExecutionReporter), response, restored
    )
    event = ChatResponseEvent.success(uuid4(), response, structured_output=row)
    ctx = MagicMock()
    ReActAgent.stop_action(Event.from_json(event.model_dump_json()), ctx)
    output = Event.from_json(ctx.send_event.call_args.args[0].model_dump_json()).output
    assert output.price.as_tuple() == Decimal("12345678901234567890.123400").as_tuple()
    assert output.time == Instant(-1, 123456789)


def test_output_schema_rowtypeinfo_round_trip():
    mem = _memory()
    event_id = uuid4()
    schema = OutputSchema(
        output_schema=RowTypeInfo(
            [BasicTypeInfo.INT_TYPE_INFO()],
            ["result"],
        )
    )
    _save_tool_request_event_context(mem, event_id, uuid4(), "ollama", None, schema)
    context = _get_tool_request_event_context(mem, event_id)
    assert isinstance(context["output_schema"], OutputSchema)
    assert context["output_schema"].output_schema.get_field_names() == ["result"]


def test_save_get_preserves_model_and_prompt_args():
    mem = _memory()
    event_id = uuid4()
    prompt_args = {"a": 1, "b": "x"}
    _save_tool_request_event_context(
        mem, event_id, uuid4(), "ollama", prompt_args, None
    )
    context = _get_tool_request_event_context(mem, event_id)
    assert context["model"] == "ollama"
    assert context["prompt_args"] == prompt_args


_PARSEABLE_CONTENT = '{"result": 42}'


def _response(extra_args) -> ChatResult:
    return ChatResult(
        message=ChatMessage.assistant([TextBlock(text=_PARSEABLE_CONTENT)])
    )


def _parse(ctx, extra_args) -> ChatMessage:
    return _generate_structured_output_with_report(
        ctx, _response(extra_args), OutputSchema(output_schema=_Result)
    )


def test_accepted_finish_reason_reports_parser_execution():
    ctx = MagicMock(spec=ExecutionReporter)

    _parse(ctx, {"finish_reason": "stop"})

    ctx.report_execution_started.assert_called_once()
    ctx.report_execution_succeeded.assert_called_once()
    ctx.report_execution_failed.assert_not_called()


def test_restored_chat_request_reaches_action_as_concrete_type() -> None:
    """A built-in event restored from JSON reaches the dispatcher as concrete.

    Follow-up (review: consumers use the concrete event directly instead of
    ``from_event``): the dispatcher routes by type string and hands the concrete
    event to its handler. If restoration degraded to a generic ``Event``, the
    isinstance assertions below would fail.
    """
    original = ChatRequestEvent(
        model="m", messages=[ChatMessage.of(MessageRole.USER, "hi")]
    )
    restored = Event.from_json(original.model_dump_json())

    assert isinstance(restored, ChatRequestEvent)
    with patch(
        "flink_agents.plan.actions.chat_model_action._process_chat_request"
    ) as handler:
        asyncio.run(process_chat_request_or_tool_response(restored, MagicMock()))
        handler.assert_awaited_once()
        assert isinstance(handler.await_args.args[0], ChatRequestEvent)
