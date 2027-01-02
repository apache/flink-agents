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
"""How content blocks become Chat Completions content parts.

The converter is shared by the OpenAI, Azure OpenAI and vLLM connections, so
these cases pin the wire shape all three send. They mirror the Java
OpenAIChatCompletionsMultimodalTest.
"""

import time

import pytest
from openai.types.chat import ChatCompletionAudio, ChatCompletionMessage

from flink_agentic_streams.api.chat_message import (
    AudioBlock,
    Base64Source,
    ChatMessage,
    ContentBlock,
    DocumentBlock,
    ImageBlock,
    MessageRole,
    TextBlock,
    ToolResultBlock,
    UnsupportedContentBlockError,
    VideoBlock,
)
from flink_agentic_streams.integrations.chat_models.openai.openai_utils import (
    convert_from_openai_message,
    convert_to_openai_message,
    requested_audio_format,
)

IMAGE_URL = "https://example.com/cat.png?sig=secret"
BASE64 = "aGVsbG8="


def test_text_only_user_message_keeps_string_content() -> None:
    """A user message without media keeps the plain string content."""
    message = ChatMessage.user([TextBlock(text="Describe "), TextBlock(text="this")])

    assert convert_to_openai_message(message)["content"] == "Describe this"


def test_user_media_becomes_ordered_content_parts() -> None:
    """Media switches the user content to parts, in block order."""
    message = ChatMessage.user(
        [
            TextBlock(text="Compare"),
            ImageBlock.from_url("image/png", IMAGE_URL),
            ImageBlock.from_base64("image/jpeg", BASE64),
        ]
    )

    assert convert_to_openai_message(message)["content"] == [
        {"type": "text", "text": "Compare"},
        {"type": "image_url", "image_url": {"url": IMAGE_URL}},
        {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{BASE64}"}},
    ]


def test_audio_becomes_input_audio() -> None:
    """WAV and MP3 audio map onto the two formats input_audio accepts."""
    message = ChatMessage.user(
        [
            AudioBlock.from_base64("audio/wav", BASE64),
            AudioBlock.from_base64("audio/mpeg", BASE64),
        ]
    )

    assert convert_to_openai_message(message)["content"] == [
        {"type": "input_audio", "input_audio": {"data": BASE64, "format": "wav"}},
        {"type": "input_audio", "input_audio": {"data": BASE64, "format": "mp3"}},
    ]


def test_document_becomes_file_part() -> None:
    """A base64 document is sent as file data with a file name."""
    message = ChatMessage.user(
        [
            DocumentBlock(
                media_type="application/pdf",
                source=Base64Source(data=BASE64),
                name="report.pdf",
            ),
            DocumentBlock.from_base64("application/pdf", BASE64),
        ]
    )

    parts = convert_to_openai_message(message)["content"]
    assert parts[0] == {
        "type": "file",
        "file": {
            "file_data": f"data:application/pdf;base64,{BASE64}",
            "filename": "report.pdf",
        },
    }
    assert parts[1]["file"]["filename"] == "document"


@pytest.mark.parametrize(
    "block",
    [
        VideoBlock.from_url("video/mp4", IMAGE_URL),
        AudioBlock.from_url("audio/wav", IMAGE_URL),
        AudioBlock.from_base64("audio/ogg", BASE64),
        DocumentBlock.from_url("application/pdf", IMAGE_URL),
    ],
    ids=["video", "audio-url", "audio-ogg", "document-url"],
)
def test_unsupported_user_blocks_fail_explicitly(block: ContentBlock) -> None:
    """Blocks without a content part fail, naming the block but not its source."""
    message = ChatMessage.user([TextBlock(text="hi"), block])

    with pytest.raises(UnsupportedContentBlockError) as error:
        convert_to_openai_message(message)

    assert f"{block.type} block" in str(error.value)
    assert "secret" not in str(error.value)
    assert BASE64 not in str(error.value)


@pytest.mark.parametrize(
    "role", [MessageRole.SYSTEM, MessageRole.ASSISTANT, MessageRole.TOOL]
)
def test_media_outside_user_messages_fails(role: MessageRole) -> None:
    """Only user messages can carry media."""
    blocks = [TextBlock(text="see"), ImageBlock.from_url("image/png", IMAGE_URL)]
    if role == MessageRole.SYSTEM:
        with pytest.raises(ValueError, match="SYSTEM messages accept only text"):
            ChatMessage(role=role, blocks=blocks)
        return
    message = (
        ChatMessage.tool(ToolResultBlock(call_id="call-1", blocks=blocks))
        if role == MessageRole.TOOL
        else ChatMessage(role=role, blocks=blocks)
    )
    with pytest.raises(UnsupportedContentBlockError, match="only user messages"):
        convert_to_openai_message(message)


def test_raw_bytes_preserved_in_provider_content_parts() -> None:
    """No extra encoding or text decoding occurs when converting binary media."""
    data = b"\xff\x00\x80\xfb"
    raw = ChatMessage.user(
        [
            ImageBlock.from_bytes("image/png", data),
            AudioBlock.from_bytes("audio/wav", data),
            DocumentBlock.from_bytes("application/pdf", data),
        ]
    )
    encoded = "/wCA+w=="
    existing = ChatMessage.user(
        [
            ImageBlock.from_base64("image/png", encoded),
            AudioBlock.from_base64("audio/wav", encoded),
            DocumentBlock.from_base64("application/pdf", encoded),
        ]
    )
    converted = convert_to_openai_message(raw)
    assert converted == convert_to_openai_message(existing)
    parts = converted["content"]
    assert parts[0]["image_url"]["url"] == f"data:image/png;base64,{encoded}"
    assert parts[1]["input_audio"]["data"] == encoded
    assert parts[2]["file"]["file_data"] == f"data:application/pdf;base64,{encoded}"
    with pytest.raises(UnsupportedContentBlockError):
        convert_to_openai_message(
            ChatMessage.user([VideoBlock.from_bytes("video/mp4", data)])
        )


def _returned_audio(content: str | None, expires_at: int) -> ChatCompletionMessage:
    return ChatCompletionMessage(
        role="assistant",
        content=content,
        audio=ChatCompletionAudio(
            id="audio-1", data=BASE64, expires_at=expires_at, transcript="Hello there"
        ),
    )


def test_returned_audio_becomes_audio_block() -> None:
    """Returned audio becomes an audio block after its transcript."""
    message = convert_from_openai_message(_returned_audio(None, 1_700_000_000), "wav")

    assert len(message.blocks) == 2
    assert message.text == "Hello there"
    audio = message.blocks[1]
    assert isinstance(audio, AudioBlock)
    assert audio.media_type == "audio/wav"
    assert audio.source == Base64Source(data=BASE64)
    assert audio.metadata == {"audio_id": "audio-1", "audio_expires_at": 1_700_000_000}


def test_returned_audio_without_data_fails() -> None:
    """Returned audio without data fails."""
    message = ChatCompletionMessage(
        role="assistant",
        content=None,
        audio=ChatCompletionAudio(
            id="audio-1", data="", expires_at=0, transcript="Hello there"
        ),
    )
    with pytest.raises(ValueError, match="audio without data"):
        convert_from_openai_message(message, "wav")


def test_returned_audio_keeps_text_content() -> None:
    """Text content is kept and the transcript is not added again."""
    message = convert_from_openai_message(_returned_audio("Hi", 1_700_000_000), "wav")

    assert len(message.blocks) == 2
    assert message.text == "Hi"


@pytest.mark.parametrize(
    ("audio_format", "media_type"),
    [
        ("mp3", "audio/mpeg"),
        ("pcm16", "audio/pcm;rate=24000"),
        ("flac", "audio/flac"),
        ("opus", "audio/opus"),
        ("aac", "audio/aac"),
        (None, "application/octet-stream"),
    ],
)
def test_returned_audio_media_type_follows_requested_format(
    audio_format: str | None, media_type: str
) -> None:
    """The media type follows the requested audio format."""
    message = convert_from_openai_message(_returned_audio(None, 0), audio_format)

    assert message.blocks[-1].media_type == media_type


def test_requested_audio_format() -> None:
    """The requested audio format is read from the audio parameter."""
    assert requested_audio_format({}) is None
    assert requested_audio_format(None) is None
    assert requested_audio_format({"audio": {"voice": "alloy", "format": "mp3"}}) == (
        "mp3"
    )


def test_returned_audio_is_sent_back_by_id_until_it_expires() -> None:
    """Returned audio is sent back by its ID until the ID expires."""
    later = int(time.time()) + 3600
    live = convert_to_openai_message(
        convert_from_openai_message(_returned_audio(None, later), "wav")
    )
    assert live == {"role": "assistant", "audio": {"id": "audio-1"}}

    earlier = int(time.time()) - 1
    expired = convert_to_openai_message(
        convert_from_openai_message(_returned_audio(None, earlier), "wav")
    )
    assert expired == {"role": "assistant", "content": "Hello there"}

    without_expiry = AudioBlock(
        media_type="audio/wav",
        source=Base64Source(data=BASE64),
        metadata={"audio_id": "audio-1"},
    )
    assert convert_to_openai_message(
        ChatMessage.assistant([TextBlock(text="Hello there"), without_expiry])
    ) == {"role": "assistant", "audio": {"id": "audio-1"}}


def test_other_audio_outside_user_messages_fails() -> None:
    """Audio outside user messages fails unless an assistant returned it."""
    returned = convert_from_openai_message(_returned_audio(None, 0), "wav").blocks[-1]
    messages = [
        ChatMessage.assistant([AudioBlock.from_base64("audio/wav", BASE64)]),
        ChatMessage.tool(ToolResultBlock(call_id="call-1", blocks=[returned])),
    ]
    for message in messages:
        with pytest.raises(
            UnsupportedContentBlockError, match="only user messages can carry media"
        ):
            convert_to_openai_message(message)
