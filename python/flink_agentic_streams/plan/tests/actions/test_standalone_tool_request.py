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
"""Tool requests that an application sends without a chat (issue #1694).

The chat Action continues only the tool responses of its own tool loops. These tests
drive the Action itself and assert the outcomes: events sent, model calls and what the
model saw, not only that nothing was raised.
"""

import asyncio
import copy
from typing import Any
from unittest.mock import MagicMock
from uuid import UUID, uuid4

import pytest

from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.event import Event
from flink_agentic_streams.api.events.tool_event import (
    ToolRequestEvent,
    ToolResponseEvent,
)
from flink_agentic_streams.api.tools.tool_response import ToolResponse
from flink_agentic_streams.plan.actions.chat_model_action import (
    process_chat_request_or_tool_response,
)
from flink_agentic_streams.plan.tests.actions.test_chat_model_action_retry import (
    _create_mock_runner_context,
)


def _tool_call_result(call_id: str) -> ChatResult:
    return ChatResult(
        message=ChatMessage.assistant(
            [ToolCallBlock(call_id=call_id, name="lookup", input={"q": call_id})]
        )
    )


def _text_result(text: str) -> ChatResult:
    return ChatResult(message=ChatMessage.assistant(text))


def _setup(*results: ChatResult) -> tuple[Any, list, MagicMock, Any]:
    model = MagicMock()
    model.allowed_script_dirs = []
    model.skills = []
    model.chat.side_effect = list(results)
    ctx, events, _, memory = _create_mock_runner_context(
        model, max_retries=0, retry_wait_interval_sec=0
    )
    return ctx, events, model, memory


def _run(event: Any, ctx: Any) -> None:
    asyncio.run(process_chat_request_or_tool_response(event, ctx))


def _answer(request: ToolRequestEvent, text: str = "ok") -> ToolResponseEvent:
    """What the tool Action sends for a request: the same IDs, copied."""
    return ToolResponseEvent(
        request_id=request.id,
        responses=[
            ToolResponse(
                call_id=call.call_id, tool_name="tool", blocks=[TextBlock(text=text)]
            )
            for call in request.tool_calls
        ],
        chat_request_id=request.chat_request_id,
    )


def _memory_state(memory: Any) -> dict[str, Any] | None:
    return copy.deepcopy(memory.get("_TOOL_CALL_CONTEXT"))


def _seen_by_model(model: MagicMock) -> str:
    return " ".join(str(call.args) for call in model.chat.call_args_list)


def test_chat_tool_requests_carry_the_chat_request_id_in_every_round() -> None:
    """Both rounds name the chat request, and the loop still finishes."""
    ctx, events, model, _ = _setup(
        _tool_call_result("a"), _tool_call_result("b"), _text_result("done")
    )
    request = ChatRequestEvent("m", [ChatMessage.user("hi")])

    _run(request, ctx)
    # The Java bridge passes both events through JSON between actions.
    first = Event.from_json(events[-1].model_dump_json())
    assert isinstance(first, ToolRequestEvent)
    assert isinstance(first.chat_request_id, UUID)
    assert first.chat_request_id == request.id

    response = Event.from_json(_answer(first).model_dump_json())
    assert isinstance(response, ToolResponseEvent)
    assert response.chat_request_id == request.id
    _run(response, ctx)
    second = events[-1]
    assert isinstance(second, ToolRequestEvent)
    assert second.id != first.id
    assert second.chat_request_id == request.id

    _run(_answer(second), ctx)
    final = events[-1]
    assert isinstance(final, ChatResponseEvent)
    assert final.request_id == request.id
    assert final.response.text == "done"
    assert model.chat.call_count == 3


def test_follow_up_keeps_response_order_and_hides_diagnostics_after_restore() -> None:
    assistant = ChatMessage.assistant(
        [ToolCallBlock(call_id=k, name="lookup", input={}) for k in ("b", "a")]
    )
    ctx, events, model, _ = _setup(ChatResult(message=assistant), _text_result("done"))
    _run(ChatRequestEvent("m", [ChatMessage.user("hi")]), ctx)
    request = events[-1]
    found = [TextBlock(text="found")]
    failed = [TextBlock(text="Lookup failed.")]
    reply = ToolResponseEvent(
        request_id=request.id,
        responses=[
            ToolResponse(call_id="b", tool_name="tool", blocks=found),
            ToolResponse(
                call_id="a",
                tool_name="tool",
                blocks=failed,
                error_message="connection refused by db-7",
            ),
        ],
        chat_request_id=request.chat_request_id,
    )

    _run(Event.from_json(reply.model_dump_json()), ctx)

    assert model.chat.call_args.args[0][-3:] == [
        assistant,
        ChatMessage.tool(ToolResultBlock(call_id="b", blocks=found)),
        ChatMessage.tool(ToolResultBlock(call_id="a", blocks=failed, is_error=True)),
    ]


def test_a_standalone_response_is_skipped_without_touching_memory() -> None:
    """No chat is pending, so nothing is sent, called or stored."""
    ctx, events, model, _ = _setup()
    ctx.sensory_memory = MagicMock()
    standalone = ToolResponseEvent(
        request_id=uuid4(),
        responses=[
            ToolResponse(
                call_id="c", tool_name="tool", blocks=[TextBlock(text="direct")]
            )
        ],
        user_context={"order": "1"},
    )

    _run(standalone, ctx)

    assert events == []
    assert model.chat.call_count == 0
    assert ctx.sensory_memory.mock_calls == []


def test_a_standalone_response_leaves_a_pending_chat_undisturbed() -> None:
    """The chat still finishes, and its model never sees the standalone result."""
    ctx, events, model, memory = _setup(_tool_call_result("a"), _text_result("done"))
    request = ChatRequestEvent("m", [ChatMessage.user("hi")])
    _run(request, ctx)
    pending = events[-1]
    assert isinstance(pending, ToolRequestEvent)
    before = _memory_state(memory)
    sent = len(events)

    _run(
        ToolResponseEvent(
            request_id=uuid4(),
            responses=[
                ToolResponse(
                    call_id="zz",
                    tool_name="tool",
                    blocks=[TextBlock(text="STANDALONE")],
                )
            ],
        ),
        ctx,
    )

    assert _memory_state(memory) == before
    assert len(events) == sent
    assert model.chat.call_count == 1

    _run(_answer(pending, "chat-result"), ctx)

    final = events[-1]
    assert isinstance(final, ChatResponseEvent)
    assert final.request_id == request.id
    assert final.response.text == "done"
    assert model.chat.call_count == 2
    seen = _seen_by_model(model)
    assert "chat-result" in seen
    assert "STANDALONE" not in seen


@pytest.mark.parametrize("missing", ["context", "messages"])
def test_missing_chat_state_raises_naming_both_ids(missing: str) -> None:
    ctx, events, model, memory = _setup()
    chat_request_id = uuid4()
    tool_request_id = uuid4()
    if missing == "messages":
        memory.set(
            "_TOOL_CALL_CONTEXT",
            {str(chat_request_id): {"tool_request_id": str(tool_request_id)}},
        )
    before = _memory_state(memory)
    lost = ToolResponseEvent(
        request_id=tool_request_id,
        responses=[
            ToolResponse(call_id="c", tool_name="tool", blocks=[TextBlock(text="x")])
        ],
        chat_request_id=chat_request_id,
    )

    with pytest.raises(RuntimeError) as raised:
        _run(lost, ctx)

    assert str(tool_request_id) in str(raised.value)
    assert str(chat_request_id) in str(raised.value)
    assert events == []
    assert model.chat.call_count == 0
    assert _memory_state(memory) == before


def test_a_chat_response_for_another_request_raises_and_keeps_the_pending_chat() -> (
    None
):
    """The entry exists, but not for this tool request."""
    ctx, events, model, memory = _setup(_tool_call_result("a"), _text_result("done"))
    request = ChatRequestEvent("m", [ChatMessage.user("hi")])
    _run(request, ctx)
    pending = events[-1]
    before = _memory_state(memory)
    sent = len(events)
    unknown_tool_request = uuid4()

    with pytest.raises(RuntimeError) as raised:
        _run(
            ToolResponseEvent(
                request_id=unknown_tool_request,
                responses=[
                    ToolResponse(
                        call_id="c", tool_name="tool", blocks=[TextBlock(text="x")]
                    )
                ],
                chat_request_id=request.id,
            ),
            ctx,
        )

    assert str(unknown_tool_request) in str(raised.value)
    assert str(request.id) in str(raised.value)
    assert len(events) == sent
    assert model.chat.call_count == 1
    assert _memory_state(memory) == before
    # The chat that is really pending can still finish.
    _run(_answer(pending), ctx)
    assert isinstance(events[-1], ChatResponseEvent)
    assert events[-1].response.text == "done"


def test_crossed_ids_leave_both_pending_chats_intact() -> None:
    ctx, events, model, memory = _setup(
        _tool_call_result("a"), _tool_call_result("b"), _text_result("done")
    )
    _run(ChatRequestEvent("m", [ChatMessage.user("first")]), ctx)
    first = events[-1]
    _run(ChatRequestEvent("m", [ChatMessage.user("second")]), ctx)
    second = events[-1]
    before = _memory_state(memory)
    crossed = _answer(first)
    crossed.set_attr("chat_request_id", second.chat_request_id)

    with pytest.raises(RuntimeError, match="Missing chat context"):
        _run(crossed, ctx)

    assert _memory_state(memory) == before
    assert model.chat.call_count == 2
    _run(_answer(first), ctx)
    assert events[-1].request_id == first.chat_request_id
