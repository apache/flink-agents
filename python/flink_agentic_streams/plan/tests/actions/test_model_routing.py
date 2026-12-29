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
import pickle
from typing import Any
from unittest.mock import AsyncMock, MagicMock, Mock
from uuid import uuid4

import pytest

from flink_agentic_streams.api.chat_message import ChatMessage, TextBlock, ToolCallBlock
from flink_agentic_streams.api.chat_models.routing import (
    CustomRoutingExecutor,
    ModelRouter,
    RoutingDecision,
    Strategies,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.tool_event import (
    ToolRequestEvent,
    ToolResponseEvent,
)
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.tools.tool_response import ToolResponse
from flink_agentic_streams.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ModelRouterExecutionMetadataKeys,
)
from flink_agentic_streams.plan.actions import chat_model_action
from flink_agentic_streams.plan.actions import react_loop_budget_utils as budget_utils
from flink_agentic_streams.plan.actions.chat_model_action import (
    chat,
    process_chat_request_or_tool_response,
)
from flink_agentic_streams.plan.resource_provider import ResourceProvider
from flink_agentic_streams.plan.routing.model_router import (
    ModelRouter as RouterResource,
)
from flink_agentic_streams.plan.tests.actions.test_chat_model_action_retry import (
    _create_mock_runner_context,
)
from flink_agentic_streams.runtime.resource_cache import ResourceCache


class Select(CustomRoutingExecutor):
    calls = 0

    def __init__(self, args) -> None:
        self.args = args

    def route(self, strategy, context):
        type(self).calls += 1
        if self.args.get("fail"):
            msg = "strategy unavailable"
            raise ValueError(msg)
        return RoutingDecision(
            self.args.get("model"), reason="custom reason", score=0.9
        )


class NoArgs(CustomRoutingExecutor):
    def route(self, strategy, context):
        return RoutingDecision.abstain()


def result(text="answer"):
    return ChatResult(message=ChatMessage.assistant(text))


def _attach_router_reports(ctx: MagicMock) -> list[dict[str, Any]]:
    reports: list[dict[str, Any]] = []

    def _record(
        status: str,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        metadata: dict[str, Any] | None,
        *,
        timestamp: str | None = None,
        problem_category: str | None = None,
    ) -> None:
        if entity_type == ExecutionEntityTypes.MODEL_ROUTER:
            reports.append(
                {
                    "status": status,
                    "execution_id": execution_id,
                    "entity_name": entity_name,
                    "metadata": dict(metadata or {}),
                    "timestamp": timestamp,
                    "problem_category": problem_category,
                }
            )

    ctx.report_execution_started.side_effect = lambda eid, et, en, md=None: _record(
        "started", eid, et, en, md
    )
    ctx.report_execution_started_at.side_effect = (
        lambda eid, et, en, md, ts: _record("started", eid, et, en, md, timestamp=ts)
    )
    ctx.report_execution_succeeded.side_effect = lambda eid, et, en, md=None: _record(
        "success", eid, et, en, md
    )
    ctx.report_execution_succeeded_at.side_effect = (
        lambda eid, et, en, md, ts: _record("success", eid, et, en, md, timestamp=ts)
    )
    ctx.report_execution_failed.side_effect = (
        lambda eid, et, en, md, err, cat=None: _record(
            "failed", eid, et, en, md, problem_category=cat
        )
    )
    ctx.report_execution_failed_at.side_effect = (
        lambda eid, et, en, md, err, cat, ts: _record(
            "failed", eid, et, en, md, timestamp=ts, problem_category=cat
        )
    )
    return reports


def _router_successes(ctx: MagicMock) -> list[dict[str, Any]]:
    return [r["metadata"] for r in ctx._router_reports if r["status"] == "success"]


def _router_failures(ctx: MagicMock) -> list[dict[str, Any]]:
    return [r for r in ctx._router_reports if r["status"] == "failed"]


def setup(strategy=None, *, fallback=False, default=None, retries=0, chat_async=False):
    builder = (
        ModelRouter.of("small", "big", "last")
        .strategy(strategy or Strategies.rules({"big": "code"}))
        .fallback(enabled=fallback)
    )
    if default is not None:
        builder.default_model(default)
    router = RouterResource(**builder.build().arguments)
    models = {name: MagicMock(model=name) for name in router.candidates}
    for model in models.values():
        model.chat.return_value = result()
        model.allowed_script_dirs = []
        model.skills = []
    ctx, events, _, memory = _create_mock_runner_context(
        models["small"],
        max_retries=retries,
        retry_wait_interval_sec=0,
        chat_async=chat_async,
    )
    ctx._router_reports = _attach_router_reports(ctx)
    ctx.has_resource.side_effect = (
        lambda name, kind: kind == ResourceType.MODEL_ROUTER and name == "router"
    )
    ctx.get_resource.side_effect = (
        lambda name, kind: router if kind == ResourceType.MODEL_ROUTER else models[name]
    )
    ctx.action_metric_group = MagicMock()
    return ctx, events, models, memory


def run(ctx, text="write CODE", request_id=None):
    asyncio.run(
        chat(request_id or uuid4(), "router", [ChatMessage.user(text)], None, None, ctx)
    )


@pytest.mark.parametrize("chat_async", [False, True])
def test_rule_selection_fallback_order_and_retry_exhaustion(chat_async):
    ctx, events, models, _ = setup(fallback=True, retries=1, chat_async=chat_async)
    models["big"].chat.side_effect = RuntimeError("big down")
    models["small"].chat.side_effect = RuntimeError("small down")
    run(ctx)
    assert models["big"].chat.call_count == models["small"].chat.call_count == 2
    assert models["last"].chat.call_count == 1
    successes = _router_successes(ctx)
    assert [m[ModelRouterExecutionMetadataKeys.SELECTED_MODEL] for m in successes] == [
        "big",
        "small",
        "last",
    ]
    assert [m[ModelRouterExecutionMetadataKeys.DECISION_SOURCE] for m in successes] == [
        ModelRouterExecutionMetadataKeys.SOURCE_STRATEGY,
        ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK,
        ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK,
    ]
    assert [m.get(ModelRouterExecutionMetadataKeys.FALLBACK_FROM) for m in successes] == [
        None,
        "big",
        "small",
    ]
    assert len(events) == 1
    response = events[-1]
    assert response.status == ChatResponseEvent.SUCCESS
    assert response.retry_count == 2
    assert response.attributes["model_routing"] == {
        "router": "router",
        "selected_model": "big",
        "final_model": "last",
        "candidates": ["small", "big", "last"],
        "decision_source": "fallback",
        "fallback_enabled": True,
        "fallback_attempted": True,
        "fallback_models_tried": ["small", "last"],
        "escalation_attempted": False,
        "escalations": [],
        "escalated_tokens": 0,
        "metadata": {},
        "reason": "matched rule: code",
    }
    durable = ctx.durable_execute_async if chat_async else ctx.durable_execute
    ids = [call.kwargs["durable_id"] for call in durable.call_args_list]
    assert ids[-5:] == ["chat:router:big"] * 2 + ["chat:router:small"] * 2 + [
        "chat:router:last"
    ]


@pytest.mark.parametrize(("default", "selected"), [(None, "small"), ("last", "last")])
def test_abstention_and_invalid_pick_use_default(default, selected):
    ctx, events, _, _ = setup(
        Strategies.custom(Select, {"model": "unknown"}), default=default
    )
    run(ctx)
    decision = _router_successes(ctx)[0]
    assert decision[ModelRouterExecutionMetadataKeys.SELECTED_MODEL] == selected
    assert (
        decision[ModelRouterExecutionMetadataKeys.DECISION_SOURCE]
        == ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT
    )
    assert ModelRouterExecutionMetadataKeys.SCORE not in decision
    assert decision[ModelRouterExecutionMetadataKeys.METADATA] == {
        "rejected_model": "unknown",
        "rejected_reason": "custom reason",
    }


def test_rule_order_and_ascii_case_folding():
    ctx, _, _, _ = setup(Strategies.rules({"last": "code", "big": "code"}))
    run(ctx)
    assert (
        _router_successes(ctx)[0][ModelRouterExecutionMetadataKeys.SELECTED_MODEL]
        == "last"
    )
    ctx, _, _, _ = setup(Strategies.rules({"big": "k"}))
    run(ctx, "\u212a")
    assert (
        _router_successes(ctx)[0][ModelRouterExecutionMetadataKeys.SELECTED_MODEL]
        == "small"
    )


def test_all_candidates_fail_once_and_retain_each_cause():
    ctx, events, models, memory = setup(fallback=True)
    for name, model in models.items():
        model.chat.side_effect = ValueError(name + " down")
    run(ctx)
    failures = [e for e in events if isinstance(e, ChatResponseEvent)]
    assert len(failures) == 1
    assert failures[0].status == ChatResponseEvent.FAILED
    assert all(name + " down" in failures[0].error for name in models)
    assert not memory.get("_ROUTING_METADATA_CONTEXT")


def test_resource_preparation_failure_can_fall_back():
    ctx, events, models, _ = setup(fallback=True)
    lookup = ctx.get_resource.side_effect

    def get(name, kind) -> Any:
        if name == "big":
            msg = "open failed"
            raise RuntimeError(msg)
        return lookup(name, kind)

    ctx.get_resource.side_effect = get
    run(ctx)
    assert events[-1].attributes["model_routing"]["final_model"] == "small"
    models["big"].chat.assert_not_called()


@pytest.mark.parametrize("strategy_error", [False, True])
def test_durable_replay_reuses_strategy_and_model_results(strategy_error):
    Select.calls = 0
    ctx, events, models, _ = setup(
        Strategies.custom(Select, {"model": "big", "fail": strategy_error}),
        fallback=True,
    )
    models["big"].chat.side_effect = RuntimeError("big down")
    records = []
    cursor = 0

    def durable(fn, *args: Any, durable_id=None, **kwargs: Any) -> Any:
        nonlocal cursor
        index = cursor
        cursor += 1
        if index < len(records):
            saved_id, payload = records[index]
            assert durable_id == saved_id
            return pickle.loads(payload)
        outcome = fn(*args, **kwargs)
        records.append((durable_id, pickle.dumps(outcome)))
        return outcome

    ctx.durable_execute.side_effect = durable
    run(ctx)
    first_response = events[-1]
    cursor = 0
    events.clear()
    run(ctx, request_id=uuid4())
    assert Select.calls == 1
    assert models["big"].chat.call_count == (0 if strategy_error else 1)
    assert models["small"].chat.call_count == (0 if strategy_error else 1)
    assert events[-1].status == first_response.status
    assert events[-1].attributes.get("error") == first_response.attributes.get("error")
    if strategy_error:
        failures = _router_failures(ctx)
        assert len(failures) == 2
        assert all(
            f["problem_category"] == ExecutionProblemCategories.MODEL_ROUTING_FAILED
            for f in failures
        )


def test_storage_failure_never_falls_back_or_sends_failure():
    ctx, events, models, _ = setup(fallback=True)
    ordinary = ctx.durable_execute.side_effect

    def durable(fn, *args: Any, durable_id=None, **kwargs: Any) -> Any:
        if durable_id.startswith("chat:"):
            msg = "storage unavailable"
            raise OSError(msg)
        return ordinary(fn, *args, durable_id=durable_id, **kwargs)

    ctx.durable_execute.side_effect = durable
    with pytest.raises(OSError, match="storage unavailable"):
        run(ctx)
    assert events == []
    assert len(_router_successes(ctx)) == 1
    for model in models.values():
        model.chat.assert_not_called()


@pytest.mark.parametrize("tool_failure", [False, True])
def test_tool_round_reuses_concrete_model_and_cleans_metadata(tool_failure):
    Select.calls = 0
    ctx, events, models, memory = setup(
        Strategies.custom(Select, {"model": "big"}), fallback=True
    )
    models["big"].chat.side_effect = [
        result([ToolCallBlock(call_id="c", name="tool", input={})]),
        RuntimeError("tool round failed") if tool_failure else result(),
    ]
    run(ctx)
    tool_request = events[-1]
    assert isinstance(tool_request, ToolRequestEvent)
    assert memory.get("_ROUTING_METADATA_CONTEXT")
    response = ToolResponseEvent(
        request_id=tool_request.id,
        responses=[
            ToolResponse(call_id="c", tool_name="tool", blocks=[TextBlock(text="done")])
        ],
        chat_request_id=tool_request.chat_request_id,
    )
    asyncio.run(process_chat_request_or_tool_response(response, ctx))
    assert Select.calls == 1
    assert len(_router_successes(ctx)) == 1
    models["small"].chat.assert_not_called()
    assert not memory.get("_ROUTING_METADATA_CONTEXT")
    if tool_failure:
        assert events[-1].status == ChatResponseEvent.FAILED
    else:
        assert events[-1].attributes["model_routing"]["final_model"] == "big"
    assert ctx.durable_execute.call_args.kwargs["durable_id"] == "chat"


@pytest.mark.parametrize(
    "request_model", ["shared", "child_router", "inherited_router"]
)
def test_scoped_model_requests_and_tool_followups(request_model, monkeypatch):
    ctx, events, models, memory = setup()

    def provider(resource) -> Mock:
        value = Mock(spec=ResourceProvider)
        value.provide.return_value = resource
        return value

    def router(candidate) -> RouterResource:
        return RouterResource(
            **ModelRouter.of(candidate).strategy(Strategies.rules({})).build().arguments
        )

    parent_router = provider(router("big"))
    inherited_router = provider(router("big"))
    root = ResourceCache(
        {
            ResourceType.MODEL_ROUTER: {
                "shared": parent_router,
                "inherited_router": inherited_router,
            },
            ResourceType.CHAT_MODEL: {"big": provider(models["big"])},
        }
    )
    child = ResourceCache(
        {
            ResourceType.CHAT_MODEL: {"shared": provider(models["small"])},
            ResourceType.MODEL_ROUTER: {"child_router": provider(router("shared"))},
        },
        parent=root,
    )
    ctx.has_resource.side_effect = child.has_resource
    ctx.get_resource.side_effect = child.get_resource
    resolver = AsyncMock(wraps=chat_model_action.resolve)
    monkeypatch.setattr(chat_model_action, "resolve", resolver)
    selected = "big" if request_model == "inherited_router" else "small"
    concrete_name = "big" if selected == "big" else "shared"
    models[selected].chat.side_effect = [
        result([ToolCallBlock(call_id="c", name="tool", input={})]),
        result("pinned final"),
    ]
    request = ChatRequestEvent(model=request_model, messages=[ChatMessage.user("hi")])
    asyncio.run(process_chat_request_or_tool_response(request, ctx))
    tool_request = events[-1]
    assert isinstance(tool_request, ToolRequestEvent)
    assert tool_request.model == concrete_name
    metadata_before = dict(memory.get("_ROUTING_METADATA_CONTEXT") or {})
    response = ToolResponseEvent(
        request_id=tool_request.id,
        responses=[
            ToolResponse(call_id="c", tool_name="tool", blocks=[TextBlock(text="done")])
        ],
        chat_request_id=tool_request.chat_request_id,
    )
    asyncio.run(process_chat_request_or_tool_response(response, ctx))

    resolver.assert_awaited_once()
    parent_router.provide.assert_not_called()
    assert models[selected].chat.call_count == 2
    for name, model in models.items():
        if name != selected:
            model.chat.assert_not_called()
    completed = events[-1]
    assert completed.request_id == request.id
    assert completed.status == ChatResponseEvent.SUCCESS
    assert completed.response.text == "pinned final"
    routing_reports = _router_successes(ctx)
    if request_model == "shared":
        assert not routing_reports
        assert "model_routing" not in completed.attributes
    else:
        assert len(routing_reports) == 1
        assert completed.attributes["model_routing"] == metadata_before[str(request.id)]
        assert completed.attributes["model_routing"]["router"] == request_model
        assert completed.attributes["model_routing"]["final_model"] == concrete_name
    assert not memory.get("_ROUTING_METADATA_CONTEXT")
    assert not memory.get("_TOOL_CALL_CONTEXT")
    child.close()
    root.close()


def test_fallback_tool_failure_reports_current_round_without_routing_metadata():
    ctx, events, models, memory = setup(fallback=True)
    models["big"].chat.side_effect = ValueError("big initial failure")
    models["small"].chat.side_effect = [
        result([ToolCallBlock(call_id="c", name="tool", input={})]),
        ValueError("small tool-round failure"),
    ]
    request_id = uuid4()
    run(ctx, request_id=request_id)
    tool_request = events[-1]
    assert isinstance(tool_request, ToolRequestEvent)
    assert (
        memory.get("_ROUTING_METADATA_CONTEXT")[str(request_id)]["final_model"]
        == "small"
    )
    asyncio.run(
        process_chat_request_or_tool_response(
            ToolResponseEvent(
                request_id=tool_request.id,
                responses=[
                    ToolResponse(
                        call_id="c", tool_name="tool", blocks=[TextBlock(text="done")]
                    )
                ],
                chat_request_id=tool_request.chat_request_id,
            ),
            ctx,
        )
    )
    completed = events[-1]
    assert completed.status == ChatResponseEvent.FAILED
    assert "small tool-round failure" in completed.error
    assert "big initial failure" not in completed.error
    assert "model_routing" not in completed.attributes
    assert not memory.get("_ROUTING_METADATA_CONTEXT")
    assert models["big"].chat.call_count == 1
    assert models["small"].chat.call_count == 2
    models["last"].chat.assert_not_called()


@pytest.mark.parametrize("outcome", ["fallback", "exhausted", "strategy_error"])
def test_routed_terminal_response_keeps_user_context(outcome):
    context = {"task": "summary", "item_id": "42"}
    if outcome == "strategy_error":
        ctx, events, models, _ = setup(Strategies.custom(Select, {"fail": True}))
    else:
        ctx, events, models, _ = setup(fallback=True)
        failing = ["big"] if outcome == "fallback" else list(models)
        for name in failing:
            models[name].chat.side_effect = RuntimeError(name + " down")
    asyncio.run(
        chat(
            uuid4(),
            "router",
            [ChatMessage.user("write CODE")],
            None,
            None,
            ctx,
            user_context=context,
        )
    )
    response = events[-1]
    assert isinstance(response, ChatResponseEvent)
    assert response.is_success == (outcome == "fallback")
    assert response.user_context == context


def test_fallback_then_tool_round_keeps_user_context():
    context = {"task": "summary", "item_id": "42"}
    ctx, events, models, _ = setup(fallback=True)
    models["big"].chat.side_effect = RuntimeError("big down")
    models["small"].chat.side_effect = [
        result([ToolCallBlock(call_id="c", name="tool", input={})]),
        result("final from small"),
    ]
    asyncio.run(
        chat(
            uuid4(),
            "router",
            [ChatMessage.user("write CODE")],
            None,
            None,
            ctx,
            user_context=context,
        )
    )
    tool_request = events[-1]
    assert isinstance(tool_request, ToolRequestEvent)
    assert tool_request.user_context is None
    response = ToolResponseEvent(
        request_id=tool_request.id,
        responses=[
            ToolResponse(call_id="c", tool_name="tool", blocks=[TextBlock(text="done")])
        ],
        chat_request_id=tool_request.chat_request_id,
    )
    asyncio.run(process_chat_request_or_tool_response(response, ctx))
    assert events[-1].response.text == "final from small"
    assert events[-1].user_context == context
    assert events[-1].attributes["model_routing"]["final_model"] == "small"


@pytest.mark.parametrize(
    ("reason", "state"),
    [
        ("TURN_BUDGET_EXCEEDED", {"turns_left": 0}),
        ("TOKEN_BUDGET_EXCEEDED", {"tokens_left": 0}),
        ("TIME_BUDGET_EXCEEDED", {"started_at_ms": 0, "max_time_ms": 1}),
    ],
)
def test_hard_budget_stops_before_routing(reason, state):
    Select.calls = 0
    ctx, events, models, memory = setup(Strategies.custom(Select, {"model": "big"}))
    request_id = uuid4()
    budget_utils.save_budget_state(memory, request_id, dict(state, mode="HARD"))
    run(ctx, request_id=request_id)
    assert Select.calls == 0
    if reason == "TIME_BUDGET_EXCEEDED":
        assert ctx.durable_execute.call_count == 1
        assert (
            ctx.durable_execute.call_args.kwargs["durable_id"]
            == "react-loop:budget-admission"
        )
    else:
        ctx.durable_execute.assert_not_called()
    assert len(events) == 1
    assert reason in events[0].error
    assert not memory.get("_LOOP_BUDGET_CONTEXT")
    for model in models.values():
        model.chat.assert_not_called()


@pytest.mark.parametrize("chat_async", [False, True])
def test_fallback_and_retry_share_turn_and_token_budget(chat_async):
    from flink_agentic_streams.api.chat_result import TokenUsage
    from flink_agentic_streams.api.react_loop_budget import ReActLoopBudget

    ctx, events, models, memory = setup(fallback=True, retries=1, chat_async=chat_async)
    truncated = ChatResult(
        message=ChatMessage.assistant("partial"),
        usage=TokenUsage(prompt_tokens=2, completion_tokens=1),
        finish_reason="length",
    )
    models["big"].chat.return_value = truncated
    models["small"].chat.return_value = ChatResult(
        message=ChatMessage.assistant(
            [ToolCallBlock(call_id="c", name="tool", input={})]
        ),
        usage=TokenUsage(prompt_tokens=3, completion_tokens=1),
    )
    request = ChatRequestEvent(
        "router",
        [ChatMessage.user("code")],
        budget=ReActLoopBudget(max_turns=1, max_tokens=20, mode="hard"),
    )
    asyncio.run(process_chat_request_or_tool_response(request, ctx))
    assert models["big"].chat.call_count == 2
    models["small"].chat.assert_called_once()
    assert budget_utils.get_budget_state(memory, request.id) == {
        "turns_left": 0,
        "tokens_left": 10,
        "mode": "HARD",
    }
    tool = events[-1]
    assert isinstance(tool, ToolRequestEvent)
    asyncio.run(
        process_chat_request_or_tool_response(
            ToolResponseEvent(
                tool.id,
                [
                    ToolResponse(
                        call_id="c", tool_name="tool", blocks=[TextBlock(text="done")]
                    )
                ],
                chat_request_id=tool.chat_request_id,
            ),
            ctx,
        )
    )
    assert "TURN_BUDGET_EXCEEDED" in events[-1].error
    models["small"].chat.assert_called_once()
    assert not memory.get("_LOOP_BUDGET_CONTEXT")
    assert not memory.get("_ROUTING_METADATA_CONTEXT")


def test_soft_budget_routes_and_falls_back_with_tools_disabled():
    ctx, events, models, memory = setup(fallback=True)
    request_id = uuid4()
    budget_utils.save_budget_state(
        memory, request_id, {"turns_left": 0, "mode": "SOFT"}
    )
    models["big"].chat.side_effect = RuntimeError("unavailable")
    models["small"].chat.return_value = result("closed")
    run(ctx, request_id=request_id)
    assert events[-1].is_success
    models["big"].chat.assert_called_once()
    models["small"].chat.assert_called_once()
    for model in models.values():
        for invocation in model.chat.call_args_list:
            assert invocation.kwargs["tools"] == []
    assert [c.kwargs["durable_id"] for c in ctx.durable_execute.call_args_list] == [
        "route:router",
        "chat:router:big:final",
        "chat:router:small:final",
    ]
    assert not memory.get("_LOOP_BUDGET_CONTEXT")


@pytest.mark.parametrize("chat_async", [False, True])
def test_soft_fallback_tool_calls_fail_after_fallback_record(chat_async):
    ctx, events, models, memory = setup(fallback=True, chat_async=chat_async)
    request_id = uuid4()
    budget_utils.save_budget_state(
        memory, request_id, {"turns_left": 0, "mode": "SOFT"}
    )
    models["big"].chat.side_effect = RuntimeError("unavailable")
    models["small"].chat.return_value = ChatResult(
        message=ChatMessage.assistant(
            [ToolCallBlock(call_id="c", name="tool", input={})]
        )
    )

    run(ctx, request_id=request_id)

    responses = [event for event in events if isinstance(event, ChatResponseEvent)]
    assert len(responses) == 1
    assert not responses[0].is_success
    assert "Soft finalization returned tool calls" in responses[0].error
    assert "TURN_BUDGET_EXCEEDED" in responses[0].error
    routing = _router_successes(ctx)
    assert [m[ModelRouterExecutionMetadataKeys.SELECTED_MODEL] for m in routing] == [
        "big",
        "small",
    ]
    assert [m[ModelRouterExecutionMetadataKeys.DECISION_SOURCE] for m in routing] == [
        ModelRouterExecutionMetadataKeys.SOURCE_STRATEGY,
        ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK,
    ]
    assert routing[1][ModelRouterExecutionMetadataKeys.FALLBACK_FROM] == "big"
    assert not any(isinstance(event, ToolRequestEvent) for event in events)
    models["big"].chat.assert_called_once()
    models["small"].chat.assert_called_once()
    models["last"].chat.assert_not_called()
    for model in models.values():
        for invocation in model.chat.call_args_list:
            assert invocation.kwargs["tools"] == []
    assert not memory.get("_LOOP_BUDGET_CONTEXT")
    assert not memory.get("_ROUTING_METADATA_CONTEXT")


@pytest.mark.parametrize("chat_async", [False, True])
def test_soft_fallback_wraps_failure_and_prepares_closing_messages_once(
    chat_async, monkeypatch
):
    ctx, events, models, memory = setup(fallback=True, retries=1, chat_async=chat_async)
    request_id = uuid4()
    other_id = str(uuid4())
    budget_utils.save_budget_state(
        memory, request_id, {"turns_left": 0, "mode": "SOFT"}
    )
    memory.set(
        "_ROUTING_METADATA_CONTEXT",
        {str(request_id): {"router": "router"}, other_id: {"router": "other"}},
    )
    closing = MagicMock(wraps=chat_model_action._closing_messages)
    monkeypatch.setattr(chat_model_action, "_closing_messages", closing)
    for name, model in models.items():
        model.prepare_request_messages.side_effect = lambda messages, args: messages
        model.chat.side_effect = ValueError(f"{name} unavailable")

    run(ctx, request_id=request_id)

    closing.assert_called_once()
    responses = [event for event in events if isinstance(event, ChatResponseEvent)]
    assert len(responses) == 1
    error = responses[0].error
    assert error.count("Soft finalization failed:") == 1
    assert error.count("budget reason: TURN_BUDGET_EXCEEDED") == 1
    for name, model in models.items():
        assert f"{name} unavailable" in error
        assert model.chat.call_count == 2
        for call in model.chat.call_args_list:
            assert call.kwargs["tools"] == []
            assert (
                sum(
                    "Give your final answer now" in (message.text or "")
                    for message in call.args[0]
                )
                == 1
            )
    assert not memory.get("_LOOP_BUDGET_CONTEXT")
    assert memory.get("_ROUTING_METADATA_CONTEXT") == {other_id: {"router": "other"}}
