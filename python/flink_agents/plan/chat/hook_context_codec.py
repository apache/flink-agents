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

from typing import Callable

from pyflink.common.typeinfo import RowTypeInfo, Types

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.hooks import ChatCallArguments, ChatCallRequest, ChatHookContext
from flink_agents.api.tools.tool import Tool
from flink_agents.plan.hooks import _ChatHookContext

_SCHEMA_TYPES = {
    "java.lang.String": Types.STRING(),
    "java.lang.Boolean": Types.BOOLEAN(),
    "java.lang.Byte": Types.BYTE(),
    "java.lang.Short": Types.SHORT(),
    "java.lang.Integer": Types.INT(),
    "java.lang.Long": Types.LONG(),
    "java.lang.Float": Types.FLOAT(),
    "java.lang.Double": Types.DOUBLE(),
    "java.lang.Character": Types.CHAR(),
    "java.math.BigDecimal": Types.BIG_DEC(),
    "java.math.BigInteger": Types.BIG_INT(),
    "java.time.Instant": Types.INSTANT(),
}


def encode_context(context: ChatHookContext) -> dict:
    """Encode complete context using only bridge-safe values."""
    args = context.request.arguments
    schema = None
    if args.output_schema is not None:
        row = args.output_schema.output_schema
        if not isinstance(row, RowTypeInfo):
            msg = "Cross-language chat hooks require a RowTypeInfo output schema"
            raise ValueError(msg)
        schema = {
            "fieldNames": row.get_field_names(),
            "types": [
                next(name for name, info in _SCHEMA_TYPES.items() if info == t)
                for t in row.get_field_types()
            ],
        }
    return {
        "name": context.request.model_name,
        "messages": [message.model_dump(mode="json") for message in args.messages],
        "prompt_args": args.prompt_args,
        "model_params": dict(args.model_params),
        "tools": None if args.tools is None else [tool.name for tool in args.tools],
        "output_schema": schema,
        "result": None
        if context.result is None
        else context.result.model_dump(mode="json"),
        "rejection": context._rejection,
    }


def decode_context(data: dict, resolve_tool: Callable[[str], Tool]) -> ChatHookContext:
    """Restore typed messages, result, and resource references."""
    schema = data.get("output_schema")
    arguments = ChatCallArguments(
        messages=tuple(ChatMessage.model_validate(m) for m in data["messages"]),
        prompt_args=data.get("prompt_args"),
        model_params=dict(data.get("model_params") or {}),
        tools=None
        if data.get("tools") is None
        else tuple(resolve_tool(name) for name in data["tools"]),
        output_schema=None
        if schema is None
        else OutputSchema(
            output_schema=RowTypeInfo(
                [_SCHEMA_TYPES[t] for t in schema["types"]],
                schema["fieldNames"],
            )
        ),
    )
    result = data.get("result")
    return _ChatHookContext(
        ChatCallRequest(data["name"], arguments),
        None if result is None else ChatResult.model_validate(result),
        data.get("rejection"),
    )
