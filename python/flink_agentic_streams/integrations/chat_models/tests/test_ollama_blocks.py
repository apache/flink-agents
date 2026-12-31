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
from unittest.mock import MagicMock

import pytest
from ollama import ChatResponse as OllamaResponse

from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    ImageBlock,
    ReasoningBlock,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
    UnsupportedContentBlockError,
)
from flink_agentic_streams.api.tools.tool_response import ToolResponse
from flink_agentic_streams.integrations.chat_models.ollama_chat_model import (
    OllamaChatModelConnection,
)


def connection(payload):
    conn = OllamaChatModelConnection(host="http://localhost:11434")
    client = MagicMock()
    client.chat.return_value = OllamaResponse(**payload)
    conn._OllamaChatModelConnection__client = client
    return conn


def test_tool_roundtrip_does_not_replay_reasoning_or_execution_data():
    conn = connection(
        {
            "message": {
                "role": "assistant",
                "content": "calling",
                "thinking": "private",
                "tool_calls": [{"function": {"name": "add", "arguments": {"x": 1}}}],
            },
            "done_reason": "stop",
            "prompt_eval_count": 0,
        }
    )
    response = conn.chat(
        [ChatMessage.user("hi")], model="local", extract_reasoning=True
    )
    call = response.tool_calls[0]
    assert call.call_id
    assert call.input == {"x": 1}
    assert response.finish_reason == "stop"
    assert response.metadata == {}
    assert response.usage.prompt_tokens == 0
    assert response.usage.completion_tokens is None
    assert isinstance(response.message.blocks[0], ReasoningBlock)
    assert response.text == "calling"
    reasoning = response.message.blocks[0]
    history = ChatMessage.assistant(
        [
            ReasoningBlock(text=reasoning.text, metadata={"custom": "in history"}),
            *response.message.blocks[1:],
        ]
    )
    result = ToolResponse(
        call_id=call.call_id, blocks=[TextBlock(text='{"answer": 2}')]
    ).to_result_block()
    conn.chat(
        [history, ChatMessage.tool(result)],
        model="local",
    )
    wire = conn.client.chat.call_args.kwargs["messages"]
    assert wire[0].content == "calling"
    assert wire[0].thinking is None
    assert wire[0].tool_name is None
    assert wire[0].tool_calls[0].function.arguments == {"x": 1}
    assert wire[1].content == '{"answer": 2}'
    assert wire[1].tool_name == "add"


def test_parallel_tool_results_resolve_tool_name_by_call_id():
    conn = connection({"message": {"role": "assistant", "content": "done"}})
    messages = [
        ChatMessage.user("What is the weather and time in Tokyo?"),
        ChatMessage.assistant(
            [
                ToolCallBlock(
                    call_id="call_1", name="get_weather", input={"city": "Tokyo"}
                ),
                ToolCallBlock(
                    call_id="call_2", name="get_time", input={"city": "Tokyo"}
                ),
            ]
        ),
        ChatMessage.tool(
            ToolResultBlock(call_id="call_2", blocks=[TextBlock(text="15:00")])
        ),
        ChatMessage.tool(
            ToolResultBlock(call_id="call_1", blocks=[TextBlock(text="22C")])
        ),
    ]
    conn.chat(messages, model="local")
    wire = conn.client.chat.call_args.kwargs["messages"]
    assert "tool_name" not in wire[0].model_dump(exclude_none=True)
    assert "tool_name" not in wire[1].model_dump(exclude_none=True)
    assert wire[2].model_dump(exclude_none=True) == {
        "role": "tool",
        "content": "15:00",
        "tool_name": "get_time",
    }
    assert wire[3].model_dump(exclude_none=True) == {
        "role": "tool",
        "content": "22C",
        "tool_name": "get_weather",
    }


def test_multi_turn_reused_call_id_resolves_prior_turn_tool_name():
    conn = connection({"message": {"role": "assistant", "content": "summary"}})
    messages = [
        ChatMessage.user("Search and summarize"),
        ChatMessage.assistant(
            [ToolCallBlock(call_id="1", name="search", input={"q": "flink"})]
        ),
        ChatMessage.tool(
            ToolResultBlock(call_id="1", blocks=[TextBlock(text="raw results")])
        ),
        ChatMessage.assistant(
            [ToolCallBlock(call_id="1", name="summarize", input={"text": "raw"})]
        ),
        ChatMessage.tool(
            ToolResultBlock(call_id="1", blocks=[TextBlock(text="short summary")])
        ),
    ]
    conn.chat(messages, model="local")
    wire = conn.client.chat.call_args.kwargs["messages"]
    assert wire[2].tool_name == "search"
    assert wire[4].tool_name == "summarize"


def test_unmatched_and_error_tool_results_handle_tool_name():
    conn = connection({"message": {"role": "assistant", "content": "ok"}})
    messages = [
        ChatMessage.tool(
            ToolResultBlock(call_id="call_1", blocks=[TextBlock(text="orphan")])
        ),
        ChatMessage.assistant(
            [ToolCallBlock(call_id="call_1", name="lookup", input={"id": 1})]
        ),
        ChatMessage.tool(
            ToolResultBlock(
                call_id="call_1",
                blocks=[TextBlock(text="not found")],
                is_error=True,
            )
        ),
        ChatMessage.tool(
            ToolResultBlock(call_id="missing", blocks=[TextBlock(text="unknown")])
        ),
    ]
    conn.chat(messages, model="local")
    wire = conn.client.chat.call_args.kwargs["messages"]
    assert wire[0].tool_name is None
    assert "tool_name" not in wire[0].model_dump(exclude_none=True)
    assert wire[2].tool_name == "lookup"
    assert wire[3].tool_name is None
    assert "tool_name" not in wire[3].model_dump(exclude_none=True)


@pytest.mark.parametrize(
    "raw", [None, "", "stop", "tool_calls", "length", "content_filter", "unexpected"]
)
@pytest.mark.parametrize("with_tools", [False, True])
def test_finish_reason_preserves_unknown_and_missing(raw, with_tools):
    message = {"role": "assistant", "content": "answer"}
    if with_tools:
        message["tool_calls"] = [{"function": {"name": "add", "arguments": {"x": 1}}}]
    conn = connection({"message": message, "done_reason": raw})
    response = conn.chat([ChatMessage.user("hi")], model="local")
    assert response.finish_reason == raw
    assert response.metadata == {}
    assert len(response.tool_calls) == int(with_tools)


def test_unsupported_media_fails_before_sending():
    conn = connection({"message": {"role": "assistant", "content": "answer"}})
    with pytest.raises(UnsupportedContentBlockError):
        conn.chat(
            [
                ChatMessage.user(
                    [ImageBlock.from_url("image/png", "https://example.com/image.png")]
                )
            ],
            model="local",
        )
    conn.client.chat.assert_not_called()
