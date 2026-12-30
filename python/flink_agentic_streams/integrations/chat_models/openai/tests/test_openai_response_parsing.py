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
import time
from unittest.mock import MagicMock

import pytest
from openai.types.chat import ChatCompletion, ChatCompletionMessage

from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    MessageRole,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.integrations.chat_models.openai.openai_chat_model import (
    OpenAIChatModelConnection,
)
from flink_agentic_streams.integrations.chat_models.openai.openai_utils import (
    convert_from_openai_message,
    convert_to_openai_message,
)


@pytest.mark.parametrize("refusal", ["I cannot help with that", ""])
def test_refusal_is_preserved_in_metadata(refusal: str) -> None:
    """A provider refusal reaches the caller through metadata."""
    # A refused response carries no content, so the reason is the only thing that
    # distinguishes it from a genuinely empty completion. An empty reason is still
    # a refusal, which a truthiness guard would silently drop. The reason belongs
    # in message metadata:
    # folding it into content would make a refusal read as an ordinary answer.
    message = ChatCompletionMessage(role="assistant", content=None, refusal=refusal)

    result = convert_from_openai_message(message)

    assert result.metadata["refusal"] == refusal
    assert result.text == ""


def test_no_refusal_key_when_refusal_absent() -> None:
    """A response that was not refused leaves no refusal key behind."""
    # Absence of the key, not a falsy value, is what marks a response that was
    # never refused.
    message = ChatCompletionMessage(role="assistant", content="ok", refusal=None)

    result = convert_from_openai_message(message)

    assert "refusal" not in result.metadata


def _tool_call_message(arguments: str) -> ChatCompletionMessage:
    return ChatCompletionMessage.model_validate(
        {
            "role": "assistant",
            "content": None,
            "tool_calls": [
                {
                    "id": "call_1",
                    "type": "function",
                    "function": {"name": "get_time", "arguments": arguments},
                }
            ],
        }
    )


@pytest.mark.parametrize("arguments", ["", "  "])
def test_blank_tool_arguments_are_read_as_no_arguments(arguments: str) -> None:
    """A tool call with blank arguments becomes a call with no arguments."""
    # Some OpenAI-compatible servers send an empty string instead of "{}" for a
    # tool that takes no arguments. The Java converter reads that as an empty map.
    result = convert_from_openai_message(_tool_call_message(arguments))

    assert list(result.tool_calls) == [
        ToolCallBlock(call_id="call_1", name="get_time", input={})
    ]


def test_tool_arguments_are_parsed_from_json() -> None:
    """Non-blank arguments are still parsed as the JSON object they carry."""
    result = convert_from_openai_message(_tool_call_message('{"zone": "UTC"}'))

    assert result.tool_calls[0].input == {"zone": "UTC"}


@pytest.mark.parametrize(
    "role", [MessageRole.SYSTEM, MessageRole.USER, MessageRole.ASSISTANT]
)
def test_convert_to_openai_message_omits_response_metadata(
    role: MessageRole,
) -> None:
    """Completion metadata held in metadata never reaches an outbound param."""
    message = ChatMessage.of(
        role,
        "hello",
        metadata={
            "model_name": "gpt-4o",
            "promptTokens": 3,
            "completionTokens": 5,
        },
    )

    param = convert_to_openai_message(message)

    assert param == {"role": role.value, "content": "hello"}


@pytest.mark.parametrize("refusal", ["I cannot help with that", ""])
def test_convert_to_openai_message_forwards_string_refusal(refusal: str) -> None:
    """A string refusal on an assistant message is sent to the provider."""
    # The outbound guard is a type check rather than a truthiness check, so an
    # empty reason forwards like any other.
    message = ChatMessage.of(MessageRole.ASSISTANT, "", metadata={"refusal": refusal})

    param = convert_to_openai_message(message)

    assert param == {"role": "assistant", "content": "", "refusal": refusal}


@pytest.mark.parametrize("refusal", [{"reason": "policy"}, 123, True])
def test_convert_to_openai_message_omits_non_string_refusal(
    refusal: object,
) -> None:
    """Only a string refusal is forwarded; a value of any other type is dropped."""
    message = ChatMessage.of(MessageRole.ASSISTANT, "", metadata={"refusal": refusal})

    param = convert_to_openai_message(message)

    assert param == {"role": "assistant", "content": ""}


def test_convert_to_openai_message_assistant_tool_calls() -> None:
    """An assistant message requesting tool calls sends them with a null content."""
    message = ChatMessage(
        role=MessageRole.ASSISTANT,
        blocks=[
            TextBlock(text=""),
            *[
                ToolCallBlock(
                    call_id="call_abc", name="get_weather", input={"city": "Berlin"}
                )
            ],
        ],
        metadata={"model_name": "gpt-4o", "promptTokens": 3},
    )

    param = convert_to_openai_message(message)

    assert set(param) == {"role", "content", "tool_calls"}
    assert param["role"] == "assistant"
    assert param["content"] is None


def test_convert_to_openai_message_tool_role_unchanged() -> None:
    """A tool result carries its call id and nothing else from metadata."""
    message = ChatMessage.tool(
        ToolResultBlock(
            call_id="call_abc",
            blocks=[TextBlock(text="42")],
        )
    )

    param = convert_to_openai_message(message)

    assert param == {"role": "tool", "content": "42", "tool_call_id": "call_abc"}


ASSISTANT_MESSAGE = {
    "role": "assistant",
    "content": "ok",
    "tool_calls": None,
    "refusal": None,
}
USAGE = {"prompt_tokens": 1, "completion_tokens": 2, "total_tokens": 3}

OMITTED = object()
"""Sentinel for a response whose choice carries no finish_reason field at all,
which is distinct from one carrying an explicit null."""


def _connection(
    finish_reason: object, usage: dict | None = None
) -> OpenAIChatModelConnection:
    """Build a connection whose stubbed transport returns one real completion.

    The transport is a mock but the payload is a genuine ``ChatCompletion``, so
    the assertions exercise the SDK's own attribute access rather than values a
    mock was told to return.

    Parameters
    ----------
    finish_reason : object
        Value for the choice's ``finish_reason``. Pass ``OMITTED`` to leave the
        field out of the payload entirely. Required, so a caller cannot omit it
        by accident and assert against an unintended shape.
    usage : dict | None
        Token usage block, or None to build a response carrying none.
    """
    choice: dict = {"index": 0, "message": ASSISTANT_MESSAGE}
    if finish_reason is not OMITTED:
        choice["finish_reason"] = finish_reason
    payload: dict = {
        "id": "chatcmpl-test",
        "object": "chat.completion",
        "created": 0,
        "model": "gpt-4o",
        "choices": [choice],
    }
    if usage is not None:
        payload["usage"] = usage

    conn = OpenAIChatModelConnection(
        api_key="test-key", api_base_url="http://localhost"
    )
    mock_client = MagicMock()
    mock_client.chat.completions.create.return_value = ChatCompletion.construct(
        **payload
    )
    conn._client = mock_client
    return conn


def _chat(conn: OpenAIChatModelConnection) -> ChatResult:
    return conn.chat(
        [ChatMessage.of(role=MessageRole.USER, content="hi")], model="gpt-4o"
    )


def test_chat_records_finish_reason() -> None:
    """The finish reason survives alongside the token metrics."""
    result = _chat(_connection("length", usage=USAGE))

    assert result.usage.prompt_tokens == 1
    assert result.finish_reason == "length"


def test_chat_records_finish_reason_when_usage_is_absent() -> None:
    """The finish reason is captured independently of the token metrics.

    promptTokens is asserted absent to confirm the metrics branch did not run,
    so the finish reason cannot have been recorded by it.
    """
    result = _chat(_connection("tool_calls"))

    assert result.usage is None
    assert result.finish_reason == "tool_calls"


def test_chat_records_unrecognized_finish_reason_verbatim() -> None:
    """A finish reason outside the documented set is stored as received."""
    result = _chat(_connection("some_vendor_reason", usage=USAGE))

    assert result.finish_reason == "some_vendor_reason"


def test_chat_records_empty_finish_reason() -> None:
    """An empty finish reason is recorded rather than discarded."""
    # The capture turns on the value being present, not on it being non-empty,
    # so an empty reason reaches finish_reason like any other string.
    result = _chat(_connection("", usage=USAGE))

    assert result.finish_reason == ""


def test_chat_omits_finish_reason_when_response_has_none() -> None:
    """A response whose choice carries no finish reason yields no key."""
    result = _chat(_connection(OMITTED, usage=USAGE))

    assert result.finish_reason is None


def test_chat_round_trips_returned_audio() -> None:
    """Returned audio comes back as a block and goes out again by its ID."""
    expires_at = int(time.time()) + 3600
    conn = OpenAIChatModelConnection(
        api_key="test-key", api_base_url="http://localhost"
    )
    mock_client = MagicMock()
    mock_client.chat.completions.create.return_value = ChatCompletion.model_validate(
        {
            "id": "chatcmpl-test",
            "object": "chat.completion",
            "created": 0,
            "model": "gpt-4o-audio-preview",
            "choices": [
                {
                    "index": 0,
                    "finish_reason": "stop",
                    "message": {
                        "role": "assistant",
                        "content": None,
                        "audio": {
                            "id": "audio-1",
                            "data": "aGVsbG8=",
                            "expires_at": expires_at,
                            "transcript": "Hello there",
                        },
                    },
                }
            ],
        }
    )
    conn._client = mock_client
    audio = {"voice": "alloy", "format": "mp3"}
    parameters = {
        "model": "gpt-4o-audio-preview",
        "modalities": ["text", "audio"],
        "audio": audio,
    }
    question = ChatMessage.of(role=MessageRole.USER, content="hi")

    reply = conn.chat([question], **parameters).message

    assert reply.text == "Hello there"
    assert reply.blocks[1].media_type == "audio/mpeg"
    assert reply.blocks[1].metadata == {
        "audio_id": "audio-1",
        "audio_expires_at": expires_at,
    }
    sent = mock_client.chat.completions.create.call_args.kwargs
    assert sent["extra_body"]["audio"] == audio

    again = ChatMessage.of(role=MessageRole.USER, content="again")
    conn.chat([question, reply, again], **parameters)

    replayed = mock_client.chat.completions.create.call_args.kwargs["messages"][1]
    assert replayed == {"role": "assistant", "audio": {"id": "audio-1"}}
