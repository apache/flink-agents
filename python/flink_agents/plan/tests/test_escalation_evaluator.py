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
import asyncio
from unittest.mock import MagicMock
from uuid import uuid4

import pytest

from flink_agents.api.chat_message import (
    ChatMessage,
    ImageBlock,
    ReasoningBlock,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agents.api.chat_models.escalation import (
    Escalation,
    QualityContext,
    QualitySignals,
)
from flink_agents.api.chat_result import ChatResult
from flink_agents.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agents.plan.resource.java.java_chat_model import JavaChatModelSetup
from flink_agents.plan.routing import escalation_evaluator as evaluator


def answer(*blocks: object) -> ChatResult:
    return ChatResult(message=ChatMessage.assistant(list(blocks)))


def context(response, messages=(), tools=(), prompt_args=None):
    return QualityContext(
        request_id=uuid4(),
        router="router",
        candidate="small",
        tier_index=0,
        tiers=("small", "big"),
        messages=list(messages),
        prompt_args=prompt_args or {},
        response=response,
        tools=list(tools),
    )


def tool(schema):
    mock = MagicMock()
    mock.name = "lookup"
    mock.metadata.args_schema = schema
    return mock


def call(**arguments: object) -> ToolCallBlock:
    return ToolCallBlock(call_id="c", name="lookup", input=arguments)


@pytest.mark.parametrize(
    ("blocks", "content", "tool_only"),
    [
        ((TextBlock(text="  "),), False, False),
        ((ReasoningBlock(text="thinking"),), False, False),
        ((ReasoningBlock(text="thinking"), call()), True, True),
        ((TextBlock(text="hi"), call()), True, False),
        ((ImageBlock.from_url("image/png", "https://x/y.png"), call()), True, False),
    ],
)
def test_content_and_tool_only_rounds(blocks, content, tool_only):
    response = answer(*blocks)
    assert evaluator.has_content(response) is content
    assert evaluator.is_tool_only_round(response) is tool_only


def test_schema_error_reports_the_first_sorted_error():
    schema = {
        "type": "object",
        "properties": {"q": {"type": "string"}, "n": {"type": "integer"}},
        "required": ["q", "n"],
    }
    error = evaluator.schema_error(tool(schema), call(q=1))
    assert error == "$: 'n' is a required property"
    assert evaluator.schema_error(tool(schema), call(q="x", n=1)) is None
    # A schema the validator cannot read is not the candidate's fault.
    assert evaluator.schema_error(tool({"type": 5}), call()) is None
    assert evaluator.schema_error(tool({}), call()) is None


def test_repeat_check_is_scoped_to_the_turn_and_ignores_key_order():
    previous = ChatMessage.assistant(
        [ToolCallBlock(call_id="a", name="lookup", input={"x": 1, "y": 2})]
    )
    result = ChatMessage.tool(ToolResultBlock(call_id="a"))
    again = [ToolCallBlock(call_id="b", name="lookup", input={"y": 2, "x": 1})]
    assert evaluator.repeats_previous_round([previous, result], again)
    assert not evaluator.repeats_previous_round(
        [previous, result, ChatMessage.user("again please")], again
    )
    assert not evaluator.repeats_previous_round([previous, result], [call(x=2)])


@pytest.mark.parametrize("hooked", [False, True])
def test_java_candidates_skip_the_tool_checks(hooked):
    java = MagicMock(spec=JavaChatModelSetup)
    model = HookedChatModelSetup(java, (lambda ctx: ctx,), ()) if hooked else java
    decision = asyncio.run(
        evaluator.evaluate(
            Escalation.tiers("small", "big"),
            uuid4(),
            "router",
            "small",
            0,
            [],
            None,
            answer(call()),
            model,
            MagicMock(),
        )
    )
    assert decision is None
    java._get_tools.assert_not_called()


def test_verifier_input_lists_prompt_arguments_without_user_text():
    response = answer(
        TextBlock(text="It is 4."), ImageBlock.from_url("image/png", "https://x/y.png")
    )
    text = evaluator.render_for_verifier(
        context(response, [ChatMessage.system("be brief")], prompt_args={"x": 2})
    )
    assert text == (
        "REQUEST:\nSYSTEM: be brief\nRequest arguments:\nx: 2"
        "\n\nANSWER:\nIt is 4.\n[image attached]"
    )


def test_can_escalate_honours_tiers_and_cap():
    policy = Escalation.tiers("small", "big", "last").max_escalations(1)
    assert evaluator.can_escalate(policy, "small", 0)
    assert not evaluator.can_escalate(policy, "big", 1)
    assert not evaluator.can_escalate(policy, "last", 0)
    assert not evaluator.can_escalate(policy, "fallback", 0)


def test_signal_class_must_implement_quality_signal():
    with pytest.raises(ValueError, match="does not implement QualitySignal"):
        evaluator.instantiate(QualitySignals.custom("builtins.dict"))
