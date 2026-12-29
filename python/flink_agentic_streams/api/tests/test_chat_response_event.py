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

"""Terminal chat response contracts."""

from uuid import uuid4

import pytest

from flink_agentic_streams.api.chat_message import ChatMessage, TextBlock
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.events.chat_event import (
    ChatResponseError,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.event import Event


def test_failed_event_round_trip_and_response_access() -> None:
    request_id = uuid4()
    event = ChatResponseEvent.failed(request_id, "TimeoutError: timed out", 2, 3)
    restored = ChatResponseEvent.from_event(
        Event.model_validate_json(event.model_dump_json())
    )
    assert restored.id == event.id
    assert restored.is_failed
    assert restored.error == "TimeoutError: timed out"
    assert restored.retry_count == 2
    assert restored.total_retry_wait_ms == 3
    with pytest.raises(ChatResponseError, match="TimeoutError: timed out") as exc:
        _ = restored.response
    assert exc.value.request_id == request_id


def test_success_response_and_error_access() -> None:
    event = ChatResponseEvent.success(
        uuid4(), ChatResult(message=ChatMessage.assistant([TextBlock(text="ok")]))
    )
    restored = ChatResponseEvent.from_event(
        Event.model_validate_json(event.model_dump_json())
    )
    assert restored.is_success
    assert restored.response.text == "ok"
    with pytest.raises(RuntimeError, match="no error"):
        _ = restored.error


@pytest.mark.parametrize(
    ("status", "response", "error"),
    [
        (
            "FAILED",
            ChatResult(message=ChatMessage.assistant([TextBlock(text="ok")])),
            "bad",
        ),
        ("SUCCESS", None, None),
        (
            "SUCCESS",
            ChatResult(message=ChatMessage.assistant([TextBlock(text="ok")])),
            "bad",
        ),
        ("FAILED", None, ""),
        ("UNKNOWN", None, None),
    ],
)
def test_invalid_payload_rejected(status, response, error) -> None:
    with pytest.raises(ValueError):
        ChatResponseEvent(uuid4(), status, response, error)


def test_old_event_without_status_rejected() -> None:
    base = Event(
        type=ChatResponseEvent.EVENT_TYPE,
        attributes={
            "request_id": uuid4(),
            "retry_count": 0,
            "total_retry_wait_ms": 0,
            "response": ChatResult(
                message=ChatMessage.assistant([TextBlock(text="ok")])
            ),
        },
    )
    # The boundary schema check rejects the missing "status" with ValueError,
    # matching Java's IllegalArgumentException from ChatResponseEvent.fromEvent.
    with pytest.raises(ValueError, match="status"):
        ChatResponseEvent.from_event(base)


def test_react_consumer_propagates_unhandled_failure() -> None:
    from flink_agentic_streams.api.agents.react_agent import ReActAgent

    event = ChatResponseEvent.failed(uuid4(), "provider failed")
    with pytest.raises(ChatResponseError, match="provider failed"):
        ReActAgent.stop_action(event, None)


def test_restored_response_retains_structured_output_and_routing() -> None:
    event = ChatResponseEvent.success(
        uuid4(),
        ChatResult(message=ChatMessage.assistant("ok")),
        structured_output={"answer": 42},
        routing_metadata={"final_model": "selected"},
    )
    payload = event.model_dump()
    assert payload["attributes"]["structured_output"] == {"answer": 42}
    assert payload["attributes"]["model_routing"] == {"final_model": "selected"}
    assert "structured_output" not in payload
    assert "routing_metadata" not in payload
    restored = Event.from_json(event.model_dump_json())
    assert isinstance(restored, ChatResponseEvent)
    assert restored.response.text == "ok"
    assert restored.structured_output == {"answer": 42}
    assert restored.routing_metadata == {"final_model": "selected"}


@pytest.mark.parametrize("structured_output", [False, 0, "", {}, []])
def test_constructor_preserves_empty_output_and_routing(structured_output) -> None:
    event = ChatResponseEvent(
        uuid4(),
        ChatResponseEvent.SUCCESS,
        response=ChatResult(message=ChatMessage.assistant("ok")),
        structured_output=structured_output,
        routing_metadata={},
    )
    restored = Event.from_json(event.model_dump_json())
    assert restored.structured_output == structured_output
    assert type(restored.structured_output) is type(structured_output)
    assert restored.routing_metadata == {}


def test_failed_response_preserves_routing_metadata() -> None:
    event = ChatResponseEvent.failed(
        uuid4(), "provider failed", routing_metadata={"final_model": "selected"}
    )
    restored = Event.from_json(event.model_dump_json())
    assert restored.is_failed
    assert restored.routing_metadata == {"final_model": "selected"}
    assert restored.structured_output is None


def test_unset_optional_output_and_routing_remain_absent() -> None:
    event = ChatResponseEvent.success(
        uuid4(), ChatResult(message=ChatMessage.assistant("ok"))
    )
    restored = Event.from_json(event.model_dump_json())
    assert restored.structured_output is None
    assert restored.routing_metadata is None
    assert "structured_output" not in restored.attributes
    assert "model_routing" not in restored.attributes


def test_constructor_rejects_invalid_routing_metadata() -> None:
    with pytest.raises(TypeError, match="routing_metadata must be a dict"):
        ChatResponseEvent.failed(uuid4(), "provider failed", routing_metadata=[])
