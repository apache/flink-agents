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
"""Request constraints and argument replacement for chat hooks."""

from dataclasses import FrozenInstanceError, replace

import pytest
from pydantic import BaseModel
from pyflink.common.typeinfo import RowTypeInfo, Types

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.hooks import (
    ChatCallArguments,
    ChatCallRequest,
    JavaOutputSchema,
)


def test_replacing_arguments_preserves_original_collections() -> None:
    tools = ["search"]
    original = ChatCallArguments(
        [ChatMessage.user("question")],
        tool_names=tools,
        model_params={"temperature": None},
    )
    tools.clear()
    updated = replace(
        original,
        model_name="fast",
        messages=[ChatMessage.user("updated")],
        tool_names=[],
    )

    assert original.messages == (ChatMessage.user("question"),)
    assert original.tool_names == ("search",)
    assert original.model_name is None
    assert updated.messages == (ChatMessage.user("updated"),)
    assert updated.tool_names == ()
    assert updated.model_name == "fast"
    assert updated.model_params == {"temperature": None}


@pytest.mark.parametrize(
    "name",
    [
        "model",
        "messages",
        "tools",
        "prompt_args",
        "output_schema",
        "schema_instruction",
    ],
)
def test_rejects_reserved_model_params(name: str) -> None:
    with pytest.raises(ValueError, match=name):
        ChatCallArguments([], model_params={name: None})


def test_distinguishes_disabled_tools_from_an_empty_selection() -> None:
    empty = ChatCallArguments([])
    selected = replace(empty, tool_names=["search"])
    assert ChatCallRequest("setup", empty, tools_allowed=True).tools_allowed
    allowed = ChatCallRequest("setup", selected, tools_allowed=True)
    assert allowed.arguments.tool_names == ("search",)

    request = ChatCallRequest("setup", empty, tools_allowed=False)
    assert not request.tools_allowed
    assert request.setup_name == "setup"
    with pytest.raises(ValueError, match="disabled"):
        ChatCallRequest("setup", selected, tools_allowed=False)


@pytest.mark.parametrize("second", [" ", "search"])
def test_rejects_blank_or_duplicate_tool_names(second: str) -> None:
    with pytest.raises(ValueError, match="Tool names"):
        ChatCallArguments([], tool_names=["search", second])


def test_isolates_output_schema_from_caller_and_hook_changes() -> None:
    row = RowTypeInfo([Types.STRING()], ["value"])
    args = ChatCallArguments([])
    request = ChatCallRequest("setup", args, OutputSchema(output_schema=row))
    row.get_field_names()[0] = "caller"
    request.output_schema.output_schema.get_field_names()[0] = "hook"
    assert request.output_schema.output_schema.get_field_names() == ["value"]

    class Answer(BaseModel):
        value: str

    schema = OutputSchema(output_schema=Answer)
    assert ChatCallRequest("setup", args, schema).output_schema.output_schema is Answer


def test_isolates_nested_row_fields_from_hook_changes() -> None:
    nested = RowTypeInfo([Types.STRING()], ["value"])
    schema = OutputSchema(output_schema=RowTypeInfo([nested], ["nested"]))
    request = ChatCallRequest("setup", ChatCallArguments([]), schema)

    nested.get_field_names()[0] = "caller"
    field = request.output_schema.output_schema.get_field_types()[0]
    field.get_field_names()[0] = "hook"
    field.get_field_types()[0] = Types.INT()

    assert nested.get_field_names() == ["caller"]
    assert nested.get_field_types() == [Types.STRING()]
    snapshot = request.output_schema.output_schema.get_field_types()[0]
    assert snapshot.get_field_names() == ["value"]
    assert snapshot.get_field_types() == [Types.STRING()]


def test_java_output_schema_is_read_only() -> None:
    schema = JavaOutputSchema("example.Answer")
    with pytest.raises(FrozenInstanceError):
        schema.description = "changed"
