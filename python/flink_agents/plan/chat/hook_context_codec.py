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
"""Flat cross-language chat hook contexts."""

from collections.abc import Sequence

from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.hooks import ChatCallArguments, ChatCallRequest, ChatHookContext
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.hooks import _ChatHookContext


def _validate_output_schema(schema: object | None) -> None:
    if schema is not None:
        msg = "Cross-language chat hooks do not support output schemas"
        raise ValueError(msg)


def _bridge_tools(tools: Sequence[Tool] | None) -> list[Tool] | None:
    if tools:
        msg = "Cross-language chat hooks do not support non-empty tool lists"
        raise ValueError(msg)
    return None if tools is None else []


def encode_context(context: ChatHookContext) -> dict:
    """Encode complete context using only bridge-safe values."""
    args = context.request.arguments
    _validate_output_schema(args.output_schema)
    return {
        "name": context.request.model_name,
        "messages": [message.model_dump(mode="json") for message in args.messages],
        "prompt_args": args.prompt_args,
        "model_params": dict(args.model_params),
        "tools": _bridge_tools(args.tools),
        "result": None
        if context.result is None
        else context.result.model_dump(mode="json"),
        "rejection": context._rejection,
    }


def decode_context(data: dict) -> ChatHookContext:
    """Restore the chat request and result."""
    _validate_output_schema(data.get("output_schema"))
    arguments = ChatCallArguments(
        messages=tuple(ChatMessage.model_validate(m) for m in data["messages"]),
        prompt_args=data.get("prompt_args"),
        model_params=dict(data.get("model_params") or {}),
        tools=_bridge_tools(data.get("tools")),
    )
    result = data.get("result")
    return _ChatHookContext(
        ChatCallRequest(data["name"], arguments),
        None if result is None else ChatResult.model_validate(result),
        data.get("rejection"),
    )
