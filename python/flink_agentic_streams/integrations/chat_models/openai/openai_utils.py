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
import json
import os
import time
import uuid
from typing import TYPE_CHECKING, Any, Dict, List, Mapping, Sequence, Tuple

import openai
from openai.types.chat import (
    ChatCompletionAudio,
    ChatCompletionContentPartParam,
    ChatCompletionMessage,
    ChatCompletionMessageParam,
    ChatCompletionMessageToolCallParam,
)

if TYPE_CHECKING:
    from openai.types.chat import (
        ChatCompletionAssistantMessageParam,
        ChatCompletionSystemMessageParam,
        ChatCompletionToolMessageParam,
        ChatCompletionUserMessageParam,
    )

from flink_agentic_streams.api.chat_message import (
    AudioBlock,
    Base64Source,
    ChatMessage,
    ContentBlock,
    DocumentBlock,
    ImageBlock,
    MediaBlock,
    MessageRole,
    TextBlock,
    ToolCallBlock,
    UnsupportedContentBlockError,
    UrlSource,
)

DEFAULT_OPENAI_API_BASE_URL = "https://api.openai.com/v1"


def resolve_openai_credentials(
    api_key: str | None = None,
    api_base_url: str | None = None,
) -> Tuple[str | None, str]:
    """Resolve OpenAI credentials.

    The order of precedence is:
    1. param
    2. env
    3. openai module
    4. default
    """
    if api_key is None:
        api_key = os.getenv("OPENAI_API_KEY") or openai.api_key or ""
    if api_base_url is None:
        # The SDK may expose its default URL as an httpx.URL.
        api_base_url = os.getenv("OPENAI_API_BASE_URL") or str(
            openai.base_url or DEFAULT_OPENAI_API_BASE_URL
        )
    return api_key, api_base_url


def _convert_to_openai_tool_call(
    tool_call: ToolCallBlock,
) -> ChatCompletionMessageToolCallParam:
    """Convert a typed call using its provider-visible ID."""
    return {
        "id": tool_call.call_id,
        "type": "function",
        "function": {"name": tool_call.name, "arguments": json.dumps(tool_call.input)},
    }


_AUDIO_FORMATS = {
    "audio/wav": "wav",
    "audio/wave": "wav",
    "audio/x-wav": "wav",
    "audio/vnd.wave": "wav",
    "audio/mpeg": "mp3",
    "audio/mp3": "mp3",
}


def _unsupported(block: ContentBlock, reason: str) -> UnsupportedContentBlockError:
    return UnsupportedContentBlockError.for_block(
        "OpenAI Chat Completions", block, reason
    )


def _data_uri(block: MediaBlock) -> str:
    return f"data:{block.media_type};base64,{block.source.data}"


def _to_content_part(block: ContentBlock) -> ChatCompletionContentPartParam:
    if isinstance(block, TextBlock):
        return {"type": "text", "text": block.text}
    if isinstance(block, ImageBlock):
        url = (
            block.source.url
            if isinstance(block.source, UrlSource)
            else _data_uri(block)
        )
        return {"type": "image_url", "image_url": {"url": url}}
    if isinstance(block, AudioBlock):
        if not isinstance(block.source, Base64Source):
            raise _unsupported(block, "audio input takes base64 data, not a URL")
        audio_format = _AUDIO_FORMATS.get(
            block.media_type.split(";", 1)[0].strip().lower()
        )
        if audio_format is None:
            raise _unsupported(block, "audio input takes WAV or MP3 only")
        return {
            "type": "input_audio",
            "input_audio": {"data": block.source.data, "format": audio_format},
        }
    if isinstance(block, DocumentBlock):
        if not isinstance(block.source, Base64Source):
            raise _unsupported(block, "file input takes base64 data, not a URL")
        # OpenAI accepts PDF documents only; other types are left for the
        # server to reject.
        return {
            "type": "file",
            "file": {
                "file_data": _data_uri(block),
                "filename": block.name if block.name is not None else "document",
            },
        }
    raise _unsupported(block, "there is no content part for it")


def _user_content(message: ChatMessage) -> str | List[ChatCompletionContentPartParam]:
    """Keep plain string content for text-only messages; media switches to parts."""
    if not any(isinstance(block, MediaBlock) for block in message.blocks):
        return message.text
    return [_to_content_part(block) for block in message.blocks]


# Block metadata of a returned audio: the ID that refers to it in later turns, and
# when that ID expires, in Unix seconds.
_AUDIO_ID = "audio_id"
_AUDIO_EXPIRES_AT = "audio_expires_at"


def _is_returned_audio(block: ContentBlock) -> bool:
    return isinstance(block, AudioBlock) and isinstance(
        block.metadata.get(_AUDIO_ID), str
    )


def _live_audio_id(message: ChatMessage) -> str | None:
    """Return the ID of the first returned audio whose ID has not expired."""
    now = int(time.time())
    for block in message.blocks:
        if _is_returned_audio(block):
            expires_at = block.metadata.get(_AUDIO_EXPIRES_AT)
            known = isinstance(expires_at, int | float) and not isinstance(
                expires_at, bool
            )
            if not known or expires_at > now:
                return block.metadata[_AUDIO_ID]
    return None


def requested_audio_format(parameters: Mapping[str, Any] | None) -> str | None:
    """Return the format the request's ``audio`` parameter asks for, or None.

    The response audio does not name its format, so the request's is the only
    record of it.
    """
    audio = (parameters or {}).get("audio")
    audio_format = audio.get("format") if isinstance(audio, Mapping) else None
    return audio_format if isinstance(audio_format, str) else None


def _audio_media_type(audio_format: str | None) -> str:
    if audio_format is None or not audio_format.strip():
        return "application/octet-stream"
    name = audio_format.strip().lower()
    if name == "mp3":
        return "audio/mpeg"
    if name == "pcm16":
        # Raw 16-bit little-endian samples at 24 kHz, without a header.
        return "audio/pcm;rate=24000"
    return f"audio/{name}"


def _require_text_only(message: ChatMessage) -> None:
    blocks = (
        message.blocks[0].blocks if message.role == MessageRole.TOOL else message.blocks
    )
    for block in blocks:
        if isinstance(block, MediaBlock) and not (
            message.role == MessageRole.ASSISTANT and _is_returned_audio(block)
        ):
            reason = (
                f"only user messages can carry media, not {message.role.value} messages"
            )
            raise _unsupported(block, reason)


def convert_to_openai_messages(
    messages: Sequence[ChatMessage],
) -> List[ChatCompletionMessageParam]:
    """Convert chat messages to OpenAI messages."""
    return [convert_to_openai_message(message) for message in messages]


def convert_to_openai_message(message: ChatMessage) -> ChatCompletionMessageParam:
    """Convert a chat message to an OpenAI message.

    Converts framework ChatMessage to the appropriate OpenAI message type:
    - TOOL role -> ChatCompletionToolMessageParam
    - ASSISTANT role with tool_calls -> ChatCompletionAssistantMessageParam
    - USER role -> ChatCompletionUserMessageParam
    - SYSTEM role -> ChatCompletionSystemMessageParam

    Only the fields OpenAI defines for each role are sent. Entries in
    metadata are not forwarded as message fields, except for an assistant refusal.
    Tool messages use the call ID and content from their ToolResultBlock.

    Only user messages can carry media, apart from audio the model returned in
    an assistant message. That audio is sent back by its ID instead of the
    message text, as long as the ID has not expired; otherwise only the text,
    its transcript, is sent. Any other media block outside a user message, or
    one the Chat Completions API has no content part for, raises
    UnsupportedContentBlockError.
    """
    role = message.role
    if role != MessageRole.USER:
        _require_text_only(message)

    # Handle SYSTEM role messages
    if role == MessageRole.SYSTEM:
        system_message: ChatCompletionSystemMessageParam = {
            "role": "system",
            "content": message.text,
        }
        return system_message

    # Handle USER role messages
    elif role == MessageRole.USER:
        user_message: ChatCompletionUserMessageParam = {
            "role": "user",
            "content": _user_content(message),
        }
        return user_message
    # Handle ASSISTANT role messages

    elif role == MessageRole.ASSISTANT:
        audio_id = _live_audio_id(message)
        if audio_id is not None:
            assistant_message: ChatCompletionAssistantMessageParam = {
                "role": "assistant",
                "audio": {"id": audio_id},
            }
        else:
            # Assistant messages may have empty content when tool_calls are present
            content = message.text if message.text or not message.tool_calls else None
            assistant_message = {"role": "assistant", "content": content}
        if message.tool_calls:
            openai_tool_calls = [
                _convert_to_openai_tool_call(tool_call)
                for tool_call in message.tool_calls
            ]
            assistant_message["tool_calls"] = openai_tool_calls

        refusal = message.metadata.get("refusal")
        if isinstance(refusal, str):
            assistant_message["refusal"] = refusal
        return assistant_message

    # Handle TOOL role messages
    elif role == MessageRole.TOOL:
        result = message.blocks[0]
        tool_message: ChatCompletionToolMessageParam = {
            "role": "tool",
            "content": "".join(
                block.text for block in result.blocks if isinstance(block, TextBlock)
            ),
            "tool_call_id": result.call_id,
        }
        return tool_message

    else:
        msg = f"Unsupported message role: {role}"
        raise ValueError(msg)


def _parse_tool_arguments(arguments: str | None) -> Dict[str, Any]:
    """Parse a tool call's JSON arguments.

    Some OpenAI-compatible servers send an empty string rather than ``{}`` for a
    call with no arguments, so blank arguments are read as none, like the Java
    converter does.
    """
    if arguments is None or not arguments.strip():
        return {}
    return json.loads(arguments)


def _convert_audio(audio: ChatCompletionAudio, audio_format: str | None) -> AudioBlock:
    if not audio.data:
        msg = "OpenAI returned audio without data."
        raise ValueError(msg)
    metadata = {}
    if audio.id is not None:
        metadata[_AUDIO_ID] = audio.id
    if audio.expires_at is not None:
        metadata[_AUDIO_EXPIRES_AT] = audio.expires_at
    return AudioBlock(
        media_type=_audio_media_type(audio_format),
        source=Base64Source(data=audio.data),
        metadata=metadata,
    )


def convert_from_openai_message(
    message: ChatCompletionMessage, audio_format: str | None = None
) -> ChatMessage:
    """Convert generated text, audio and tool calls, retaining refusal metadata.

    Returned audio becomes an AudioBlock whose media type follows
    ``audio_format``, the format the request asked for. Its ID and expiry are
    kept in the block metadata under ``audio_id`` and ``audio_expires_at``.
    When the message has no text content, the audio transcript becomes a
    TextBlock before it.
    """
    blocks = []
    if message.content:
        blocks.append(TextBlock(text=message.content))
    if message.audio is not None:
        if not message.content and message.audio.transcript:
            blocks.append(TextBlock(text=message.audio.transcript))
        blocks.append(_convert_audio(message.audio, audio_format))
    blocks.extend(
        ToolCallBlock(
            call_id=call.id or str(uuid.uuid4()),
            name=call.function.name,
            input=_parse_tool_arguments(call.function.arguments),
        )
        for call in message.tool_calls or []
    )
    metadata = {} if message.refusal is None else {"refusal": message.refusal}
    return ChatMessage(role=MessageRole.ASSISTANT, blocks=blocks, metadata=metadata)
