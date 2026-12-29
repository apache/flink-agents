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
"""Convert ordinary tool returns to text responses and normalize sub-agent results.

A sub-agent result reaches the caller as an opaque object, but from here on it is
carried in a tool message and re-bound after a failover, so it must hold nothing
that JSON cannot express. Such a payload is rejected with the path where it was
found instead of being dropped or silently stringified.

A sub-agent that declares a result type is read through it: the type says how to
interpret a result the checks below would refuse, and what comes out is only what
the type declares.
"""

import base64
import json
import math
from functools import cache
from typing import Any

from pydantic import TypeAdapter

from flink_agentic_streams.api.chat_message import TextBlock
from flink_agentic_streams.api.hooks import CallRejectedError
from flink_agentic_streams.api.tools import ToolResponse
from flink_agentic_streams.plan.exceptions import InvalidToolArgumentsError


def to_tool_response(value: Any) -> ToolResponse:
    """Convert ordinary tool returns to text, preserving explicit responses.

    Strings are used directly. Other values are serialized as JSON, with bytes
    and bytearrays represented as Base64 strings, including in nested values.
    If serialization fails, the value's string representation is used.
    """
    if isinstance(value, ToolResponse):
        return value
    try:
        text = (
            value
            if isinstance(value, str)
            else json.dumps(
                value,
                ensure_ascii=False,
                allow_nan=False,
                default=_tool_result_json_default,
            )
        )
    except (TypeError, ValueError):
        text = str(value)
    return ToolResponse.text(text)


def tool_execution_failure(
    tool_name: str | None, failure: BaseException
) -> ToolResponse:
    """Describe an exception the framework caught while preparing or running a tool.

    The model sees explicit rejections and feedback on its own arguments.
    Unexpected exceptions stay in the application diagnostic.
    """
    if isinstance(failure, CallRejectedError):
        return ToolResponse.error(str(failure))
    if isinstance(failure, InvalidToolArgumentsError) and failure.model_feedback:
        return failed_response(failure.model_feedback, failure)
    subject = "Tool" if tool_name is None else f"Tool `{tool_name}`"
    return failed_response(f"{subject} execute failed.", failure)


def failed_response(model_text: str, failure: BaseException) -> ToolResponse:
    """Pair model-facing text with an exception kept as the application diagnostic."""
    return ToolResponse(
        blocks=[TextBlock(text=model_text)],
        error_message=str(failure) or type(failure).__name__,
    )


def _tool_result_json_default(value: Any) -> str:
    if isinstance(value, bytes | bytearray):
        return base64.b64encode(value).decode("ascii")
    msg = f"Object of type {type(value).__name__} is not JSON serializable"
    raise TypeError(msg)


def normalize_agent_result(raw: Any, result_type: type = object) -> Any:
    """Reject a payload JSON cannot express, and reduce the rest to plain containers.

    Parameters
    ----------
    raw : Any
        The result a sub-agent produced.
    result_type : type = object
        The type the sub-agent declares for its result, or :class:`object` when
        it declares none, in which case ``raw`` is taken as it arrived.

    Returns:
    -------
    Any
        The result in generic form: dicts, lists and scalars only.
    """
    if result_type is object:
        _require_json_compatible(raw, "result")
        return json.loads(json.dumps(raw, allow_nan=False))
    # Two conversions: the first reads the result as the declared type, which is
    # what admits a payload the compatibility check below would refuse; the
    # second reduces that back to plain containers, so what is reported and
    # re-bound after a failover is the same generic form the undeclared path
    # produces.
    adapter = _adapter_for(result_type)
    generic = adapter.dump_python(adapter.validate_python(raw), mode="json")
    # Still required: a declared type can render a field JSON cannot express, and
    # the result outlives this call in a tool message and in state.
    _require_json_compatible(generic, "result")
    return generic


@cache
def _adapter_for(result_type: type) -> TypeAdapter[Any]:
    """The adapter of a declared result type, built once per type.

    Building one validates the type against pydantic, which is far more than a
    single result report should cost, and the set of declared types is bounded by
    the sub-agents in the plan.
    """
    return TypeAdapter(result_type)


def to_chat_message_content(value: Any) -> str:
    """Render a value as the content of the tool message handed back to the model."""
    if value is None:
        return "null"
    if isinstance(value, bool | dict | list | tuple):
        return json.dumps(
            value, separators=(",", ":"), ensure_ascii=False, allow_nan=False
        )
    return str(value)


def _require_json_compatible(value: Any, path: str) -> None:
    if value is None or isinstance(value, str | bool):
        return
    if isinstance(value, int | float):
        _require_finite_number(value, path)
        return
    if isinstance(value, dict):
        for key, item in value.items():
            if not isinstance(key, str):
                msg = f"Map keys in sub-agent result must be strings at {path}"
                raise TypeError(msg)
            _require_json_compatible(item, f"{path}.{key}")
        return
    if isinstance(value, list | tuple):
        for index, item in enumerate(value):
            _require_json_compatible(item, f"{path}[{index}]")
        return
    msg = (
        f"Sub-agent result must be JSON-compatible at {path}, "
        f"found {type(value).__name__}"
    )
    raise TypeError(msg)


def _require_finite_number(number: float, path: str) -> None:
    if isinstance(number, float) and not math.isfinite(number):
        msg = f"Non-finite number in sub-agent result at {path}"
        raise ValueError(msg)
