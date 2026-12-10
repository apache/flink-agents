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

from typing import Any

from pyflink.common.typeinfo import RowTypeInfo, Types

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.function import PythonFunction
from flink_agents.api.hooks import ChatCallRequest, ChatHookContext
from flink_agents.api.resource import ResourceType
from flink_agents.plan.chat.hooked_chat_model import resolve_hook, snapshot_request
from flink_agents.plan.exceptions import is_cancellation, raise_if_uncapturable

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
    req = context.request
    schema = None
    if req.output_schema is not None:
        row = req.output_schema.output_schema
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
        "name": req.model_name,
        "messages": [message.model_dump(mode="json") for message in req.messages],
        "prompt_args": req.prompt_args,
        "model_params": dict(req.model_params),
        "tools": None if req.tools is None else [tool.name for tool in req.tools],
        "output_schema": schema,
        "result": None
        if context.result is None
        else context.result.model_dump(mode="json"),
        "rejection": context._rejection,
    }


def _tool(resources: Any, name: str) -> Any:
    tool = resources.get_resource(name, ResourceType.TOOL)
    from flink_agents.api.tools.tool import Tool

    if isinstance(tool, Tool):
        return tool
    from flink_agents.runtime.python_java_utils import from_java_tool

    return from_java_tool(tool)


def decode_context(data: dict, resource_context: Any) -> ChatHookContext:
    """Restore typed messages, result, and resource references."""
    schema = data.get("output_schema")
    request = ChatCallRequest(
        data["name"],
        tuple(ChatMessage.model_validate(m) for m in data["messages"]),
        data.get("prompt_args"),
        dict(data.get("model_params") or {}),
        None
        if data.get("tools") is None
        else tuple(_tool(resource_context, name) for name in data["tools"]),
        None
        if schema is None
        else OutputSchema(
            output_schema=RowTypeInfo(
                [_SCHEMA_TYPES[t] for t in schema["types"]],
                schema["fieldNames"],
            )
        ),
    )
    result = data.get("result")
    return ChatHookContext(
        request,
        None if result is None else ChatResult.model_validate(result),
        data.get("rejection"),
    )


def java_chat_hook(adapter: Any, function: Any, cache: Any) -> Any:
    """Resolve a Java hook for a Python-owned scoped chain."""
    if adapter is None:
        msg = "Java chat hooks require a Java runtime"
        raise ValueError(msg)

    def apply(context: ChatHookContext) -> ChatHookContext:
        data = adapter.invokeJavaChatHook(
            function.qualname,
            function.method_name,
            function.parameter_types,
            encode_context(context),
        )
        updated = decode_context(data, cache)
        if context.result is not None:
            # The foreign side validates post-hook identity before serialization.
            updated = ChatHookContext(context.request, updated.result)
        return updated

    return apply


def invoke_python_chat_hook(
    module: str, qualname: str, data: dict, adapter: Any
) -> dict:
    """Invoke a Python hook from Java without returning Python object handles."""
    from flink_agents.plan.resource.java.java_resource_wrapper import (
        JavaResourceContextWrapper,
    )

    try:
        context = decode_context(data, JavaResourceContextWrapper(adapter))
        if context.result is not None:
            context = ChatHookContext(snapshot_request(context.request), context.result)
        hook = resolve_hook(
            PythonFunction(module=module, qualname=qualname).as_callable()
        )
        updated = hook(context)
        encoded = encode_context(updated)
    except BaseException as error:
        raise_if_uncapturable(error)
        if is_cancellation(error):
            # Pemja otherwise erases Python cancellation types.
            return {"cancelled": str(error)}
        raise
    else:
        if context.result is not None:
            return {**data, "result": encoded["result"]}
        return encoded
