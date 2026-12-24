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
from unittest.mock import MagicMock, patch
from uuid import uuid4

import pytest
from pydantic import BaseModel
from pyflink.common.typeinfo import BasicTypeInfo, RowTypeInfo

from flink_agents.api.agents.react_agent import OutputSchema
from flink_agents.api.chat_message import (
    ChatMessage,
    ImageBlock,
    MessageRole,
    TextBlock,
)
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.events.chat_event import ChatRequestEvent
from flink_agents.api.events.event import Event
from flink_agents.api.memory_object import MemoryType
from flink_agents.api.tools.tool_response import ToolResponse
from flink_agents.api.trace import ExecutionReporter
from flink_agents.plan.actions.chat_model_action import (
    _TOOL_CALL_CONTEXT,
    _clean_llm_response,
    _generate_structured_output_with_report,
    _get_tool_request_event_context,
    _save_tool_request_event_context,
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


def test_tool_request_event_context_stores_primitive_only():
    mem = _memory()
    _save_tool_request_event_context(
        mem,
        uuid4(),
        [ChatMessage.user("hi")],
        uuid4(),
        "ollama",
        {"k": "v"},
        OutputSchema(output_schema=_Result),
    )
    _assert_primitive(mem.get(_TOOL_CALL_CONTEXT))


def test_tool_request_event_context_round_trip():
    mem = _memory()
    event_id = uuid4()
    chat_id = uuid4()
    _save_tool_request_event_context(
        mem,
        event_id,
        [],
        chat_id,
        "ollama",
        None,
        OutputSchema(output_schema=_Result),
    )
    context = _get_tool_request_event_context(mem, event_id, chat_id, [])
    assert isinstance(context["output_schema"], OutputSchema)
    assert context["output_schema"].output_schema is _Result
    assert context["model"] == "ollama"


def test_get_context_none_output_schema():
    mem = _memory()
    event_id = uuid4()
    chat_id = uuid4()
    _save_tool_request_event_context(mem, event_id, [], chat_id, "ollama", None, None)
    assert mem.get(_TOOL_CALL_CONTEXT)[str(chat_id)]["output_schema"] is None
    context = _get_tool_request_event_context(mem, event_id, chat_id, [])
    assert context["output_schema"] is None


def test_tool_round_preserves_message_order_after_normalization():
    mem = _memory()
    event_id, chat_id = uuid4(), uuid4()
    initial = ChatMessage.user("hi")
    _save_tool_request_event_context(
        mem, event_id, [initial], chat_id, "ollama", None, None
    )
    extra = ChatMessage.tool(ToolResponse.text("result").to_result_block("call"))
    context = _get_tool_request_event_context(mem, event_id, chat_id, [extra])
    assert context["messages"] == [initial, extra]
    assert _get_tool_request_event_context(mem, event_id, chat_id, []) is None


def test_output_schema_rowtypeinfo_round_trip():
    mem = _memory()
    event_id = uuid4()
    schema = OutputSchema(
        output_schema=RowTypeInfo(
            [BasicTypeInfo.INT_TYPE_INFO()],
            ["result"],
        )
    )
    chat_id = uuid4()
    _save_tool_request_event_context(mem, event_id, [], chat_id, "ollama", None, schema)
    context = _get_tool_request_event_context(mem, event_id, chat_id, [])
    assert isinstance(context["output_schema"], OutputSchema)
    assert context["output_schema"].output_schema.get_field_names() == ["result"]


def test_save_get_preserves_model_and_prompt_args():
    mem = _memory()
    event_id = uuid4()
    prompt_args = {"a": 1, "b": "x"}
    chat_id = uuid4()
    _save_tool_request_event_context(
        mem, event_id, [], chat_id, "ollama", prompt_args, None
    )
    context = _get_tool_request_event_context(mem, event_id, chat_id, [])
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
