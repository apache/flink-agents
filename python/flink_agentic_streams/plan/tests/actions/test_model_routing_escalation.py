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
"""Quality-triggered escalation through the chat model action."""

import asyncio
from dataclasses import replace
from typing import Any, Callable, ClassVar
from unittest.mock import MagicMock
from uuid import uuid4

import cloudpickle
import pytest
from pydantic import BaseModel, ConfigDict
from pyflink.common.typeinfo import RowTypeInfo, Types

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage, TextBlock, ToolCallBlock
from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelSetup
from flink_agentic_streams.api.chat_models.escalation import (
    Escalation,
    QualityContext,
    QualitySignal,
    QualitySignals,
    QualityVerdict,
)
from flink_agentic_streams.api.chat_models.routing import ModelRouter, Strategies
from flink_agentic_streams.api.chat_result import ChatResult, TokenUsage
from flink_agentic_streams.api.decision_models import (
    DecisionResult,
    PredicateAnswer,
    RefusalAnswer,
)
from flink_agentic_streams.api.events.chat_event import ChatResponseEvent
from flink_agentic_streams.api.events.tool_event import (
    ToolRequestEvent,
    ToolResponseEvent,
)
from flink_agentic_streams.api.hooks import ChatHookContext
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.skills import LOAD_SKILL_TOOL
from flink_agentic_streams.api.tools.tool_response import ToolResponse
from flink_agentic_streams.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ModelRouterExecutionMetadataKeys,
)
from flink_agentic_streams.plan.actions import react_loop_budget_utils as budget_utils
from flink_agentic_streams.plan.actions.chat_model_action import (
    chat,
    process_chat_request_or_tool_response,
)
from flink_agentic_streams.plan.actions.tool_call_action import process_tool_request
from flink_agentic_streams.plan.chat.chat_hook_chain import ChatHookChain, NamedChatHook
from flink_agentic_streams.plan.chat.chat_tool_resolver import ChatToolResolver
from flink_agentic_streams.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agentic_streams.plan.resource.java.java_chat_model import JavaChatModelSetup
from flink_agentic_streams.plan.routing.model_router import (
    ModelRouter as RouterResource,
)
from flink_agentic_streams.plan.tests.actions.test_chat_model_action_retry import (
    _create_mock_runner_context,
    _SchemaSetup,
    _stub_prompt_rendering,
)


def result(content="answer", *, tokens=None):
    usage = None
    if tokens is not None:
        usage = TokenUsage(prompt_tokens=tokens[0], completion_tokens=tokens[1])
    return ChatResult(message=ChatMessage.assistant(content), usage=usage)


def call(name: str = "lookup", **arguments: object) -> ToolCallBlock:
    return ToolCallBlock(call_id="c", name=name, input=arguments)


class Rejects(QualitySignal):
    seen: ClassVar[list] = []

    def __init__(self, args) -> None:
        self.args = args

    def evaluate(self, context: QualityContext) -> QualityVerdict:
        type(self).seen.append((context.candidate, context.tier_index))
        if context.response.text == self.args["reject"]:
            return QualityVerdict.escalate_with("weak answer", 0.1)
        return QualityVerdict.accept()


class Raises(QualitySignal):
    def evaluate(self, context: QualityContext) -> QualityVerdict:
        msg = "signal broke"
        raise RuntimeError(msg)


def setup(
    escalation,
    *,
    default=None,
    max_retries=0,
    strategy=None,
    fallback=False,
    decision=None,
    chat_async=False,
):
    builder = ModelRouter.of("small", "big", "last").escalation(escalation)
    if default is not None:
        builder.default_model(default)
    if strategy is not None:
        builder.strategy(strategy)
    builder.fallback(enabled=fallback)
    router = RouterResource(**builder.build().arguments)
    models = {name: MagicMock(model=name) for name in router.candidates}
    tool = MagicMock()
    tool.name = "lookup"
    tool.metadata.args_schema = {
        "type": "object",
        "properties": {"q": {"type": "string"}},
        "required": ["q"],
    }
    for model in models.values():
        model.chat.return_value = result()
        model.allowed_script_dirs = []
        model.skills = []
        model.get_tool_names.return_value = ["lookup"]
        model._get_tools.return_value = [tool]
        _stub_prompt_rendering(model)
        model.skill_discovery_prompt = None
        model.inject_framework_instructions.side_effect = (
            lambda *args,
            model=model,
            **kwargs: BaseChatModelSetup.inject_framework_instructions(
                model, *args, **kwargs
            )
        )
    ctx, events, _, memory = _create_mock_runner_context(
        models["small"],
        max_retries=max_retries,
        retry_wait_interval_sec=0,
        chat_async=chat_async,
    )
    for model in models.values():
        model.will_apply_native_structured_output = MagicMock(return_value=False)

    def get_resource(name: str, kind: ResourceType) -> object:
        if kind == ResourceType.MODEL_ROUTER:
            return router
        if kind == ResourceType.DECISION_MODEL:
            return decision
        return models[name]

    ctx.has_resource.side_effect = (
        lambda name, kind: kind == ResourceType.MODEL_ROUTER and name == "router"
    )
    ctx.get_resource.side_effect = get_resource
    ctx.action_metric_group = MagicMock()
    reports: list[dict] = []

    def _record(status, eid, et, en, md=None, *, ts=None, cat=None) -> None:
        if et == ExecutionEntityTypes.MODEL_ROUTER:
            reports.append(
                {
                    "status": status,
                    "execution_id": eid,
                    "entity_name": en,
                    "metadata": dict(md or {}),
                    "timestamp": ts,
                    "problem_category": cat,
                }
            )

    ctx.report_execution_started.side_effect = lambda eid, et, en, md=None: _record(
        "started", eid, et, en, md
    )
    ctx.report_execution_started_at.side_effect = lambda eid, et, en, md, ts: _record(
        "started", eid, et, en, md, ts=ts
    )
    ctx.report_execution_succeeded.side_effect = lambda eid, et, en, md=None: _record(
        "success", eid, et, en, md
    )
    ctx.report_execution_succeeded_at.side_effect = lambda eid, et, en, md, ts: _record(
        "success", eid, et, en, md, ts=ts
    )
    ctx.report_execution_failed.side_effect = (
        lambda eid, et, en, md, err, cat=None: _record(
            "failed", eid, et, en, md, cat=cat
        )
    )
    ctx.report_execution_failed_at.side_effect = (
        lambda eid, et, en, md, err, cat, ts: _record(
            "failed", eid, et, en, md, ts=ts, cat=cat
        )
    )
    ctx._router_reports = reports
    return ctx, events, models, memory


def hooked_small(small, hooks):
    resolver = ChatToolResolver(small.resource_context, lambda _: False)
    return HookedChatModelSetup("small", small, hooks, resolver)


def setup_with_verifier(probability):
    decision = MagicMock()
    decision.decide.return_value = DecisionResult(
        answers={"quality": PredicateAnswer(probability_true=probability)}
    )
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.decision("judge", 0.5)),
        decision=decision,
    )
    return ctx, events, models, decision


def run(ctx, text="question", schema=None, *, closing=False):
    request_id = uuid4()
    if closing:
        budget_utils.save_budget_state(
            ctx.sensory_memory, request_id, {"turns_left": 0, "mode": "SOFT"}
        )
    asyncio.run(chat(request_id, "router", [ChatMessage.user(text)], None, schema, ctx))


def durable_ids(ctx, *, asynchronous=False):
    durable = ctx.durable_execute_async if asynchronous else ctx.durable_execute
    return [c.kwargs["durable_id"] for c in durable.call_args_list]


def router_successes(ctx):
    return [r["metadata"] for r in ctx._router_reports if r["status"] == "success"]


def router_failures(ctx):
    return [r for r in ctx._router_reports if r["status"] == "failed"]


def test_empty_answer_moves_the_request_up_a_tier():
    ctx, events, models, _ = setup(Escalation.tiers("small", "big", "last"))
    models["small"].chat.return_value = result("", tokens=(10, 2))
    models["big"].chat.return_value = result("good")
    run(ctx)
    response = events[-1]
    assert response.status == ChatResponseEvent.SUCCESS
    assert response.response.text == "good"
    models["last"].chat.assert_not_called()
    routing = response.attributes["model_routing"]
    assert routing["final_model"] == "big"
    assert routing["decision_source"] == "escalation"
    assert routing["escalation_attempted"] is True
    assert routing["escalated_tokens"] == 12
    assert routing["fallback_models_tried"] == []
    assert routing["escalations"] == [
        {
            "from": "small",
            "to": "big",
            "signal": "structural",
            "reason": "empty response: no text, media or tool call",
            "discarded_tokens": 12,
        }
    ]
    hop = router_successes(ctx)[-1]
    assert (
        hop[ModelRouterExecutionMetadataKeys.DECISION_SOURCE]
        == ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION
    )
    assert hop[ModelRouterExecutionMetadataKeys.SELECTED_MODEL] == "big"
    assert hop[ModelRouterExecutionMetadataKeys.SIGNAL] == "structural"
    assert hop[ModelRouterExecutionMetadataKeys.ESCALATED_FROM] == "small"
    assert hop[ModelRouterExecutionMetadataKeys.DISCARDED_TOKENS] == 12
    assert durable_ids(ctx)[-2:] == ["chat:router:small", "chat:router:big"]


def test_last_tier_and_cap_accept_on_quality():
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big", "last").max_escalations(1)
    )
    models["small"].chat.return_value = result("")
    models["big"].chat.return_value = result("")
    run(ctx)
    # One hop allowed: big answers, empty or not.
    assert events[-1].status == ChatResponseEvent.SUCCESS
    assert events[-1].attributes["model_routing"]["final_model"] == "big"
    models["last"].chat.assert_not_called()


def test_custom_signal_rejects_with_a_durable_record():
    Rejects.seen = []
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(
            QualitySignals.custom(Rejects, {"reject": "meh"})
        )
    )
    models["small"].chat.return_value = result("meh")
    models["big"].chat.return_value = result("meh")
    run(ctx)
    # The last tier is never judged.
    assert Rejects.seen == [("small", 0)]
    assert events[-1].response.text == "meh"
    escalation = events[-1].attributes["model_routing"]["escalations"][0]
    assert escalation["signal"] == (
        "custom:flink_agentic_streams.plan.tests.actions.test_model_routing_escalation.Rejects"
    )
    assert escalation["score"] == 0.1
    assert "escalate:router:small:0" in durable_ids(ctx)


def test_failing_signal_fails_the_request():
    ctx, events, models, memory = setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(Raises))
    )
    run(ctx)
    assert events[-1].status == ChatResponseEvent.FAILED
    assert "signal broke" in str(events[-1].error)
    models["big"].chat.assert_not_called()
    assert not memory.get("_ROUTING_METADATA_CONTEXT")
    failures = router_failures(ctx)
    assert len(failures) == 1
    assert (
        failures[0]["problem_category"]
        == ExecutionProblemCategories.MODEL_ROUTING_FAILED
    )
    assert (
        failures[0]["metadata"][ModelRouterExecutionMetadataKeys.DECISION_SOURCE]
        == ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION
    )
    assert (
        failures[0]["metadata"][ModelRouterExecutionMetadataKeys.ESCALATED_FROM]
        == "small"
    )


def test_decision_signal_judges_answers_but_not_tool_requests():
    ctx, events, models, decision = setup_with_verifier(0.2)
    models["small"].chat.side_effect = [result([call(q="x")]), result("weak")]
    models["big"].chat.return_value = result("strong")
    run(ctx)
    assert isinstance(events[-1], ToolRequestEvent)
    decision.decide.assert_not_called()
    asyncio.run(
        process_chat_request_or_tool_response(
            ToolResponseEvent(
                events[-1].id,
                [
                    ToolResponse(
                        call_id="c", tool_name="tool", blocks=[TextBlock(text="found")]
                    )
                ],
                chat_request_id=events[-1].chat_request_id,
            ),
            ctx,
        )
    )
    assert decision.decide.call_count == 1
    request = decision.decide.call_args.args[0]
    assert request.input.startswith("REQUEST:\nUSER: question")
    assert request.input.endswith("ANSWER:\nweak")
    response = events[-1]
    assert response.response.text == "strong"
    routing = response.attributes["model_routing"]
    # The tool round folds its hop into the block the initial round saved.
    assert routing["final_model"] == "big"
    assert routing["selected_model"] == "small"
    assert routing["escalations"][0]["signal"] == "decision_model:judge"
    assert routing["escalations"][0]["score"] == 0.2
    # The verifier call is a durable call of its own, asynchronous by default.
    assert durable_ids(ctx, asynchronous=True) == ["escalate:router:small"]
    ids = durable_ids(ctx)
    # The current tier keeps "chat" in a tool round; the escalated attempt gets its own.
    assert ids[-1] == "chat:router:big"


def test_tool_call_checks_reject_before_the_tool_runs():
    ctx, events, models, _ = setup(Escalation.tiers("small", "big"))
    models["small"].chat.return_value = result([call(q=1)])
    models["big"].chat.return_value = result("done")
    run(ctx)
    assert events[-1].response.text == "done"
    reason = events[-1].attributes["model_routing"]["escalations"][0]["reason"]
    assert reason.startswith("arguments for tool 'lookup' fail its schema:")
    assert not any(isinstance(e, ToolRequestEvent) for e in events)


def test_unknown_tool_and_repeated_round_escalate():
    ctx, events, models, _ = setup(Escalation.tiers("small", "big"))
    models["small"].chat.return_value = result([call("missing")])
    run(ctx)
    reason = events[-1].attributes["model_routing"]["escalations"][0]["reason"]
    assert reason == "call to tool 'missing' that the candidate does not have"

    ctx, events, models, _ = setup(Escalation.tiers("small", "big"))
    models["small"].chat.side_effect = [result([call(q="x")]), result([call(q="x")])]
    run(ctx)
    asyncio.run(
        process_chat_request_or_tool_response(
            ToolResponseEvent(
                events[-1].id,
                [
                    ToolResponse(
                        call_id="c", tool_name="tool", blocks=[TextBlock(text="found")]
                    )
                ],
                chat_request_id=events[-1].chat_request_id,
            ),
            ctx,
        )
    )
    reason = events[-1].attributes["model_routing"]["escalations"][0]["reason"]
    assert reason == "tool call repeated with identical arguments in consecutive rounds"


class _Answer(BaseModel):
    value: int


@pytest.mark.parametrize("hook", ["none", "pre", "post"])
def test_infeasible_native_schema_falls_back_without_retry(hook):
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big"), fallback=True, max_retries=2
    )
    small = models["small"]
    small.get_tool_names.return_value = []
    check = small.will_apply_native_structured_output
    if hook != "none":
        check = small.will_apply_native_structured_output_with_params
        chain = ChatHookChain(**{hook: (NamedChatHook("noop", lambda c: c),)})
        models["small"] = hooked_small(small, chain)
    check.side_effect = ValueError("NATIVE infeasible")
    models["big"].chat.return_value = result('{"value": 42}')
    run(ctx, schema=OutputSchema(output_schema=_Answer))

    check.assert_called_once()
    small.chat.assert_not_called()
    response = events[-1]
    assert response.structured_output == _Answer(value=42)
    assert response.retry_count == 0
    assert response.routing_metadata["final_model"] == "big"
    assert response.routing_metadata["fallback_attempted"]
    assert not response.routing_metadata["escalation_attempted"]


def test_unrenderable_schema_fails_before_any_model_call():
    class InvalidAnswer(BaseModel):
        callback: Callable[[int], int]

    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big"), fallback=True, max_retries=1
    )
    run(ctx, schema=OutputSchema(output_schema=InvalidAnswer))

    assert events[-1].is_failed
    assert "InvalidAnswer cannot be rendered" in events[-1].error
    assert [i for i in durable_ids(ctx) if i.startswith("chat:")] == [
        "chat:router:small"
    ]
    for model in models.values():
        model.chat.assert_not_called()
    models["big"].will_apply_native_structured_output.assert_not_called()


def test_deferred_schema_can_be_completed_before_routing():
    class DeferredAnswer(BaseModel):
        model_config = ConfigDict(defer_build=True)
        value: int

    ctx, events, models, _ = setup(Escalation.tiers("small", "big"))
    models["small"].chat.return_value = result('{"value": 3}')
    run(ctx, schema=OutputSchema(output_schema=DeferredAnswer))
    assert events[-1].attributes["structured_output"] == DeferredAnswer(value=3)
    models["big"].chat.assert_not_called()


@pytest.mark.parametrize(
    ("answer", "native", "reason"),
    [
        ("", True, "empty response"),
        ("not json", False, "answer could not be shaped into the output schema:"),
    ],
)
def test_invalid_answer_skips_quality_signals(answer, native, reason):
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(Raises))
    )
    models["small"].will_apply_native_structured_output.return_value = native
    models["small"].chat.return_value = result(answer)
    models["big"].chat.return_value = result('{"value": 3}')
    run(ctx, schema=OutputSchema(output_schema=_Answer))
    response = events[-1]
    assert response.status == ChatResponseEvent.SUCCESS
    assert response.attributes["structured_output"] == _Answer(value=3)
    escalation = response.attributes["model_routing"]["escalations"][0]
    assert escalation["signal"] == "structural"
    assert escalation["reason"].startswith(reason)
    # Neither case should retry or call the model for a conversion.
    assert models["small"].chat.call_count == 1
    esc_records = [
        r
        for r in ctx._router_reports
        if r["metadata"].get(ModelRouterExecutionMetadataKeys.DECISION_SOURCE)
        == ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION
    ]
    assert [r["status"] for r in esc_records] == ["started", "success"]
    if answer:
        # Schema rejection excludes parser time from the escalation.
        assert esc_records[0]["timestamp"] == esc_records[1]["timestamp"]


@pytest.mark.parametrize(
    ("field_type", "invalid", "valid", "expected"),
    [
        (Types.LONG(), '"7"', "7", 7),
        (Types.STRING(), r'"\ud800"', '"ok"', "ok"),
    ],
)
def test_incompatible_row_field_escalates_before_the_response_is_emitted(
    field_type, invalid, valid, expected
):
    ctx, events, models, _ = setup(Escalation.tiers("small", "big"))
    models["small"].chat.return_value = result('{"value":' + invalid + "}")
    models["big"].chat.return_value = result('{"value":' + valid + "}")
    run(ctx, schema=OutputSchema(output_schema=RowTypeInfo([field_type], ["value"])))
    response = events[-1]
    assert response.structured_output.value == expected
    for name in ("small", "big"):
        instruction = models[name].chat.call_args.kwargs["schema_instruction"]
        assert "match the schema" in instruction
        assert '"required":["value"]' in instruction
    assert response.routing_metadata["escalations"][0]["signal"] == "structural"
    assert models["small"].chat.call_count == models["big"].chat.call_count == 1


def test_verifier_judges_the_native_conversion():
    ctx, events, models, decision = setup_with_verifier(0.9)
    models["small"].will_apply_native_structured_output.return_value = True
    models["small"].chat.side_effect = [result("value is 2"), result('{"value": 1}')]
    run(ctx, schema=OutputSchema(output_schema=_Answer))
    response = events[-1]
    assert response.status == ChatResponseEvent.SUCCESS
    assert response.attributes["structured_output"] == _Answer(value=1)
    assert response.attributes["model_routing"]["escalations"] == []
    models["big"].chat.assert_not_called()
    # The finalizing call runs without tools under its own durable id.
    assert models["small"].chat.call_args.kwargs["tools"] == []
    decision.decide.assert_called_once()
    assert decision.decide.call_args.args[0].input.endswith('ANSWER:\n{"value": 1}')
    assert "chat:router:small:final" in durable_ids(ctx)


@pytest.mark.parametrize("valid", [True, False])
def test_validates_post_hook_answer_before_calling_verifier(valid):
    ctx, events, models, verifier = setup_with_verifier(0.9)
    small = models["small"]
    small.render_prompt.side_effect = _SchemaSetup(
        connection="test",
        model="small",
        prompt=Prompt.from_text("Answer in {language}"),
    ).render_prompt
    small.will_apply_native_structured_output_with_params.return_value = True
    small.chat.side_effect = [result("draft"), result('{"value": 1}')]
    models["big"].chat.return_value = result('{"value": 3}')
    steps = []

    def pre(c: ChatHookContext) -> ChatHookContext:
        steps.append("pre")
        assert [m.text for m in c.request.arguments.messages] == [
            "Answer in French",
            "original",
        ]
        return c.replace_arguments(
            replace(c.request.arguments, messages=[ChatMessage.user("edited")])
        )

    def post(c: ChatHookContext) -> ChatHookContext:
        steps.append("post")
        assert c.result.text == '{"value": 1}'
        return c.set_result_message(
            ChatMessage.assistant('{"value": 2}' if valid else "invalid")
        )

    hooks = ChatHookChain((NamedChatHook("pre", pre),), (NamedChatHook("post", post),))
    models["small"] = hooked_small(small, hooks)
    asyncio.run(
        chat(
            uuid4(),
            "router",
            [ChatMessage.user("original")],
            {"language": "French"},
            OutputSchema(output_schema=_Answer),
            ctx,
        )
    )
    assert steps == ["pre", "post"]
    assert events[-1].structured_output == _Answer(value=2 if valid else 3)
    if valid:
        verifier.decide.assert_called_once()
        text = verifier.decide.call_args.args[0].input
        assert "SYSTEM: Answer in French" in text
        assert "USER: original" in text
        assert "edited" not in text
        assert text.endswith('ANSWER:\n{"value": 2}')
    else:
        verifier.decide.assert_not_called()
        assert events[-1].routing_metadata["escalations"][0]["signal"] == "structural"


@pytest.mark.parametrize(
    ("converted", "signal"),
    [("not json", "structural"), ('{"value": 1}', "decision_model:judge")],
)
def test_rejection_discards_both_native_calls(converted, signal):
    ctx, events, models, decision = setup_with_verifier(0.2)
    models["small"].will_apply_native_structured_output.return_value = True
    models["small"].chat.side_effect = [
        result("draft", tokens=(5, 1)),
        result(converted, tokens=(3, 2)),
    ]
    models["big"].chat.return_value = result('{"value": 2}')
    run(ctx, schema=OutputSchema(output_schema=_Answer))
    response = events[-1]
    assert response.attributes["structured_output"] == _Answer(value=2)
    escalation = response.attributes["model_routing"]["escalations"][0]
    assert escalation["signal"] == signal
    assert decision.decide.call_count == (0 if signal == "structural" else 1)
    assert escalation["discarded_tokens"] == 11
    native = models["small"].chat.call_args_list[0]
    prompt = models["big"].chat.call_args
    assert native.args[0] == prompt.args[0] == [ChatMessage.user("question")]
    assert "every required field" in native.kwargs["schema_instruction"]
    assert "match the schema" in prompt.kwargs["schema_instruction"]


def test_cap_counts_hops_from_earlier_rounds():
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big", "last").max_escalations(1)
    )
    models["small"].chat.return_value = result("")
    models["big"].chat.side_effect = [result([call(q="x")]), result("")]
    run(ctx)
    assert isinstance(events[-1], ToolRequestEvent)
    asyncio.run(
        process_chat_request_or_tool_response(
            ToolResponseEvent(
                events[-1].id,
                [
                    ToolResponse(
                        call_id="c", tool_name="tool", blocks=[TextBlock(text="found")]
                    )
                ],
                chat_request_id=events[-1].chat_request_id,
            ),
            ctx,
        )
    )
    # The initial round used the one hop, so the tool round accepts big's answer.
    response = events[-1]
    assert response.status == ChatResponseEvent.SUCCESS
    routing = response.attributes["model_routing"]
    assert routing["final_model"] == "big"
    assert [e["to"] for e in routing["escalations"]] == ["big"]
    models["last"].chat.assert_not_called()


def test_decision_signal_failure_fails_and_a_refusal_accepts():
    decision = MagicMock()
    decision.decide.side_effect = RuntimeError("judge down")
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.decision("judge", 0.5)),
        decision=decision,
    )
    run(ctx)
    assert events[-1].status == ChatResponseEvent.FAILED
    assert "judge down" in str(events[-1].error)
    models["big"].chat.assert_not_called()

    decision = MagicMock()
    decision.decide.return_value = DecisionResult(answers={"quality": RefusalAnswer()})
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.decision("judge", 0.5)),
        decision=decision,
    )
    run(ctx)
    assert events[-1].status == ChatResponseEvent.SUCCESS
    assert events[-1].response.text == "answer"
    models["big"].chat.assert_not_called()


def test_no_verifier_when_the_only_higher_tier_failed():
    decision = MagicMock()
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.decision("judge", 0.5)),
        default="big",
        max_retries=1,
        fallback=True,
        decision=decision,
    )
    models["big"].chat.side_effect = RuntimeError("down")
    run(ctx)
    decision.decide.assert_not_called()
    assert models["big"].chat.call_count == 2
    assert events[-1].retry_count == 1
    assert events[-1].response.text == "answer"
    routing = events[-1].attributes["model_routing"]
    assert routing["escalations"] == []
    assert routing["decision_source"] == "fallback"


def failed_middle_tier():
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big", "last").max_escalations(1),
        default="big",
        fallback=True,
    )
    models["big"].chat.side_effect = RuntimeError("down")
    return ctx, events, models


def test_escalation_skips_the_failed_middle_tier():
    ctx, events, models = failed_middle_tier()
    models["small"].chat.return_value = result("")
    run(ctx)
    models["big"].chat.assert_called_once()
    assert [
        m[ModelRouterExecutionMetadataKeys.SELECTED_MODEL]
        for m in router_successes(ctx)
    ] == ["big", "small", "last"]
    routing = events[-1].attributes["model_routing"]
    assert [(h["from"], h["to"]) for h in routing["escalations"]] == [("small", "last")]


def test_schema_rejection_skips_the_failed_middle_tier():
    ctx, events, models = failed_middle_tier()
    models["small"].chat.return_value = result("not json")
    models["last"].chat.return_value = result('{"value": 3}')
    run(ctx, schema=OutputSchema(output_schema=_Answer))
    models["big"].chat.assert_called_once()
    assert events[-1].attributes["structured_output"] == _Answer(value=3)
    assert events[-1].attributes["model_routing"]["escalations"][0]["to"] == "last"


def test_tool_continuation_skips_the_failed_middle_tier():
    ctx, events, models = failed_middle_tier()
    models["small"].chat.side_effect = [result([call(q="x")]), result("")]
    run(ctx)
    asyncio.run(
        process_chat_request_or_tool_response(
            ToolResponseEvent(
                events[-1].id,
                [
                    ToolResponse(
                        call_id="c", tool_name="tool", blocks=[TextBlock(text="found")]
                    )
                ],
                chat_request_id=events[-1].chat_request_id,
            ),
            ctx,
        )
    )
    models["big"].chat.assert_called_once()
    assert models["small"].chat.call_count == 2
    assert events[-1].attributes["model_routing"]["escalations"][0]["to"] == "last"


def test_fallback_skips_a_rejected_tier_and_records_both():
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big"),
        strategy=Strategies.rules({}),
        fallback=True,
    )
    models["small"].chat.return_value = result("")
    models["big"].chat.side_effect = RuntimeError("big down")
    models["last"].chat.return_value = result("from last")
    run(ctx)
    response = events[-1]
    assert response.response.text == "from last"
    routing = response.attributes["model_routing"]
    assert routing["fallback_attempted"] is True
    assert routing["fallback_models_tried"] == ["last"]
    assert routing["decision_source"] == "fallback"
    assert [e["to"] for e in routing["escalations"]] == ["big"]
    assert models["small"].chat.call_count == 1
    fallback = [
        m
        for m in router_successes(ctx)
        if m[ModelRouterExecutionMetadataKeys.DECISION_SOURCE]
        == ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK
    ]
    assert [m[ModelRouterExecutionMetadataKeys.REASON] for m in fallback] == [
        "fallback after model 'big' failed"
    ]
    assert [m[ModelRouterExecutionMetadataKeys.FALLBACK_FROM] for m in fallback] == [
        "big"
    ]


@pytest.mark.parametrize("tiers_only", [True, False])
def test_tiers_only_router_starts_on_the_first_tier(tiers_only):
    strategy = None if tiers_only else Strategies.rules({"big": "never"})
    ctx, events, models, _ = setup(Escalation.tiers("small", "big"), strategy=strategy)
    run(ctx)
    assert events[-1].attributes["model_routing"]["selected_model"] == "small"
    assert (
        router_successes(ctx)[0][ModelRouterExecutionMetadataKeys.DECISION_SOURCE]
        == ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT
    )
    assert "route:router" in durable_ids(ctx)


class SeesMessages(QualitySignal):
    seen: ClassVar[list] = []

    def evaluate(self, context: QualityContext) -> QualityVerdict:
        SeesMessages.seen.append([m.text for m in context.messages])
        return QualityVerdict.accept()


def test_signal_sees_the_prompt_the_candidate_received():
    # A bound prompt can render differently each time; the gate must judge the
    # request the candidate answered, not a second rendering of it.
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(SeesMessages))
    )
    small = models["small"]
    renders = iter(["A", "B"])
    small.render_prompt.side_effect = lambda messages, args: [
        ChatMessage.system(next(renders)),
        *messages,
    ]
    sent = []

    def chat(messages, prompt_args=None, tools=None) -> ChatResult:
        # Like a real setup: render the prompt unless the messages are prepared.
        if prompt_args is not None:
            messages = small.prepare_request_messages(messages, prompt_args)
        sent.append([m.text for m in messages])
        messages.append(ChatMessage.user("provider only"))
        return result()

    small.chat.side_effect = chat
    SeesMessages.seen.clear()
    run(ctx)
    assert sent == [["A", "question"]]
    assert SeesMessages.seen == [["A", "question"]]


@pytest.mark.parametrize("closing", [False, True])
def test_signal_sees_the_prompt_rendered_by_the_java_setup(closing):
    ctx, _, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(SeesMessages))
    )
    small = MagicMock(
        spec=JavaChatModelSetup, model="small", skills=[], allowed_script_dirs=[]
    )
    models["small"] = small
    small.render_prompt.return_value = [
        ChatMessage.system("remote prompt"),
        ChatMessage.user("question"),
    ]
    small.chat.return_value = result()
    SeesMessages.seen.clear()
    run(ctx, closing=closing)
    small.render_prompt.assert_called_once()
    small.chat.assert_called_once()
    assert small.chat.call_args.kwargs["prompt_args"] is None
    assert small.chat.call_args.args[0][0].text == "remote prompt"
    assert SeesMessages.seen == [["remote prompt", "question"]]


def test_closing_turn_signal_sees_the_task_without_the_instruction(monkeypatch):
    # A soft-budget closing turn sends a final-answer instruction last; like Java,
    # the gate judges the answer against the task, not that instruction.
    monkeypatch.setattr(
        budget_utils, "try_start_turn", lambda ctx, request_id: "TURN_BUDGET_EXCEEDED"
    )
    monkeypatch.setattr(budget_utils, "is_soft_limit", lambda memory, request_id: True)
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(SeesMessages))
    )
    SeesMessages.seen.clear()
    run(ctx)
    sent = models["small"].chat.call_args.args[0]
    assert [m.text for m in sent][:-1] == ["question"]
    assert "final answer" in sent[-1].text
    assert SeesMessages.seen == [["question"]]


def test_schema_instruction_only_reaches_provider():
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(SeesMessages))
    )
    models["small"].chat.return_value = result('{"value": 42}')
    SeesMessages.seen.clear()
    run(ctx, schema=OutputSchema(output_schema=_Answer))

    assert events[0].structured_output == _Answer(value=42)
    assert (
        "match the schema"
        in models["small"].chat.call_args.kwargs["schema_instruction"]
    )
    assert SeesMessages.seen == [["question"]]


@pytest.mark.parametrize("closing", [False, True])
def test_signal_sees_original_prompt_and_final_answer(closing):
    ctx, events, models, _ = setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(SeesMessages))
    )
    small = models["small"]

    def pre(c: ChatHookContext) -> ChatHookContext:
        assert c.request.tools_allowed == (not closing)
        assert [m.text for m in c.request.arguments.messages] == ["A", "question"]
        return c.replace_arguments(
            replace(
                c.request.arguments,
                messages=[ChatMessage.system("edited"), ChatMessage.user("question")],
                tool_names=[LOAD_SKILL_TOOL],
            )
        )

    small.get_tool_names.return_value = [LOAD_SKILL_TOOL]
    small._get_tools.return_value[0].name = LOAD_SKILL_TOOL
    hooks = ChatHookChain(
        (NamedChatHook("pre", pre),),
        (
            NamedChatHook(
                "post", lambda c: c.set_result_message(ChatMessage.assistant("post"))
            ),
        ),
    )
    models["small"] = hooked_small(small, hooks)
    renders = iter(["A", "B"])
    small.render_prompt.side_effect = lambda messages, args: [
        ChatMessage.system(next(renders)),
        *messages,
    ]
    small.skill_discovery_prompt = "Available skills"
    SeesMessages.seen.clear()
    run(ctx, closing=closing)
    assert events[-1].status == ChatResponseEvent.SUCCESS
    small.render_prompt.assert_called_once()
    small.chat.assert_called_once()
    sent = [m.text for m in small.chat.call_args.args[0]]
    if closing:
        assert "Give your final answer now" in sent.pop()
    expected = ["edited", "question"]
    if not closing:
        expected.insert(1, "Available skills")
    assert sent == expected
    assert events[-1].response.text == "post"
    assert small.chat.call_args.kwargs["tools"] == (
        [] if closing else small._get_tools.return_value
    )
    assert SeesMessages.seen == [["A", "question"]]


def test_added_tool_passes_gate_and_runs():
    ctx, events, models, _ = setup(Escalation.tiers("small", "big"))
    small = models["small"]
    lookup = small._get_tools.return_value[0]
    lookup.call.return_value = ToolResponse.text("found")
    small.skills = None
    small.get_tool_names.return_value = ["removed"]
    small._get_tools.return_value = []
    small.chat.return_value = result([call(q="x")])
    scope = MagicMock()
    scope.get_resource.return_value = lookup
    resolver = ChatToolResolver(scope, lambda name: name == "lookup")
    models["lookup"] = lookup
    hooks = ChatHookChain(
        (
            NamedChatHook(
                "select",
                lambda c: c.replace_arguments(
                    replace(c.request.arguments, tool_names=["lookup"])
                ),
            ),
        )
    )
    models["small"] = HookedChatModelSetup("small", small, hooks, resolver)
    run(ctx)
    assert small.chat.call_args.kwargs["tools"] == [lookup]
    event = events[-1]
    assert isinstance(event, ToolRequestEvent)
    asyncio.run(process_tool_request(event, ctx))
    (response,) = events[-1].responses
    assert response.call_id == "c"
    assert response.is_success()
    lookup.call.assert_called_once_with(q="x")
    assert small.get_tool_names.return_value == ["removed"]


@pytest.mark.parametrize("gated", [False, True])
def test_unknown_tool_in_cached_call_fails_before_gate_or_dispatch(gated):
    ctx, events, models, _ = setup(Escalation.tiers("small", "big"), fallback=True)
    small = models["small"]
    small.get_tool_names.return_value = []
    small._get_tools.return_value = []

    def pre(c: ChatHookContext) -> ChatHookContext:
        return c.replace_arguments(
            replace(c.request.arguments, tool_names=["lookup"])
        ).set_result_message(ChatMessage.assistant([call(q="x")]))

    hooks = ChatHookChain((NamedChatHook("pre", pre),))
    models["small"] = hooked_small(small, hooks)
    if gated:
        run(ctx)
        assert events[-1].status == ChatResponseEvent.SUCCESS
        assert events[-1].routing_metadata["decision_source"] == "fallback"
        models["big"].chat.assert_called_once()
    else:
        asyncio.run(chat(uuid4(), "small", [ChatMessage.user("hi")], None, None, ctx))
        assert events[-1].status == ChatResponseEvent.FAILED
        assert "Unknown tool selected by chat hook: lookup" in str(events[-1].error)
    small.chat.assert_not_called()
    small.resource_context.get_resource.assert_not_called()


@pytest.mark.parametrize("gated", [False, True])
def test_removed_tool_cannot_pass_validation_or_run(gated):
    ctx, events, models, _ = setup(Escalation.tiers("small", "big"))
    small = models["small"]
    small.skills = None
    small.chat.return_value = result([call(q="x")])
    models["big"].chat.return_value = result("safe")
    hooks = ChatHookChain(
        (
            NamedChatHook(
                "remove",
                lambda c: c.replace_arguments(
                    replace(c.request.arguments, tool_names=[])
                ),
            ),
        )
    )
    models["small"] = hooked_small(small, hooks)
    if gated:
        run(ctx)
        assert events[-1].response.text == "safe"
    else:
        asyncio.run(chat(uuid4(), "small", [ChatMessage.user("hi")], None, None, ctx))
        asyncio.run(process_tool_request(events[-1], ctx))
        assert "not enabled" in events[-1].responses[0].error_message
    small._get_tools.return_value[0].call.assert_not_called()


def test_replay_of_post_failure_during_conversion_preserves_fallback_and_token_usage():
    ctx, events, models, memory = setup(Escalation.tiers("small", "big"), fallback=True)
    small = models["small"]
    small.skills = None
    small.will_apply_native_structured_output_with_params.return_value = True
    small.chat.side_effect = [
        result("draft", tokens=(3, 2)),
        result("{}", tokens=(2, 1)),
    ]
    models["big"].chat.return_value = result([call(q="x")])

    post_calls = 0

    def post(c: ChatHookContext) -> ChatHookContext:
        nonlocal post_calls
        post_calls += 1
        msg = "post failed"
        raise ValueError(msg)

    hooks = ChatHookChain(post=(NamedChatHook("post", post),))
    models["small"] = hooked_small(small, hooks)
    journal = {}

    def durable(fn, *args: Any, durable_id=None, **kwargs: Any) -> Any:
        if durable_id not in journal:
            journal[durable_id] = cloudpickle.dumps(fn(*args, **kwargs))
        return cloudpickle.loads(journal[durable_id])

    ctx.durable_execute.side_effect = durable
    request_id = uuid4()
    for _ in range(2):
        events.clear()
        ctx._router_reports.clear()
        ctx.durable_execute.reset_mock()
        budget_utils.save_budget_state(
            memory, request_id, {"tokens_left": 100, "turns_left": 2, "mode": "HARD"}
        )
        asyncio.run(
            chat(
                request_id,
                "router",
                [ChatMessage.user("question")],
                None,
                OutputSchema(output_schema=_Answer),
                ctx,
            )
        )
        assert isinstance(events[-1], ToolRequestEvent)
        assert events[-1].model == "big"
        assert (
            router_successes(ctx)[-1][ModelRouterExecutionMetadataKeys.DECISION_SOURCE]
            == ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK
        )
        assert durable_ids(ctx) == [
            "route:router",
            "chat:router:small:pre",
            "chat:router:small",
            "chat:router:small:final",
            "chat:router:big",
        ]
        assert budget_utils.get_budget_state(memory, request_id)["tokens_left"] == 92
    assert post_calls == 1
    assert small.chat.call_count == 2
    models["big"].chat.assert_called_once()
