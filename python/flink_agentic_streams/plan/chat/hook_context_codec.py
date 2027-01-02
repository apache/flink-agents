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

from __future__ import annotations

from typing import TYPE_CHECKING

from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.hooks import (
    ChatCallArguments,
    ChatCallRequest,
    JavaOutputSchema,
)
from flink_agentic_streams.plan.hooks import _ChatHookContext

if TYPE_CHECKING:
    from flink_agentic_streams.api.agents.types import OutputSchema
    from flink_agentic_streams.api.hooks import ChatHookContext


def _describe_schema(schema: OutputSchema | JavaOutputSchema | None) -> str | None:
    if schema is None:
        return None
    if isinstance(schema, JavaOutputSchema):
        return schema.description
    value = schema.output_schema
    if isinstance(value, type):
        return f"{value.__module__}.{value.__qualname__}"
    return str(value)


def _encode_arguments(args: ChatCallArguments) -> dict:
    return {
        "model_name": args.model_name,
        "messages": [message.model_dump(mode="json") for message in args.messages],
        "tool_names": list(args.tool_names),
        "model_params": dict(args.model_params),
    }


def _decode_arguments(data: dict) -> ChatCallArguments:
    return ChatCallArguments(
        messages=tuple(ChatMessage.model_validate(m) for m in data["messages"]),
        model_name=data["model_name"],
        tool_names=data["tool_names"],
        model_params=data["model_params"],
    )


def encode_context(context: ChatHookContext) -> dict:
    """Send the current request and result as bridge-safe values."""
    request = context.request
    result = context.result
    return {
        **_encode_arguments(request.arguments),
        "setup_name": request.setup_name,
        "tools_allowed": request.tools_allowed,
        "output_schema_description": _describe_schema(request.output_schema),
        "result": None if result is None else result.model_dump(mode="json"),
    }


def decode_context(data: dict) -> _ChatHookContext:
    """Restore the caller's request constraints and invocation result."""
    description = data.get("output_schema_description")
    request = ChatCallRequest(
        data["setup_name"],
        _decode_arguments(data),
        JavaOutputSchema(description) if description is not None else None,
        tools_allowed=data["tools_allowed"],
    )
    result = data["result"]
    return _ChatHookContext(
        request, None if result is None else ChatResult.model_validate(result)
    )


def encode_changes(context: _ChatHookContext, *, post: bool) -> dict:
    """Return only replaceable fields to the owner of the invocation."""
    changes = {} if post else _encode_arguments(context.request.arguments)
    if context._rejection is not None:
        changes["rejection"] = context._rejection
    if context._replacement is not None:
        changes["message"] = context._replacement.model_dump(mode="json")
    return changes


def apply_changes(context: ChatHookContext, changes: dict) -> ChatHookContext:
    """Apply foreign updates through the same checks as local updates."""
    if "rejection" in changes:
        return context.reject_chat_call(changes["rejection"])
    if "messages" in changes:
        context.replace_arguments(_decode_arguments(changes))
    if "message" in changes:
        context.set_result_message(ChatMessage.model_validate(changes["message"]))
    return context
