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
"""Tool hooks through plan transport, scoped lookup, and the tool action."""

import asyncio
from dataclasses import replace
from typing import Any
from unittest.mock import MagicMock

import pytest

from flink_agents.api.agents.agent import Agent
from flink_agents.api.decorators import hook, tool
from flink_agents.api.function import JavaFunction
from flink_agents.api.hooks import (
    CallRejectedError,
    Hook,
    HookContext,
    HookExecutionError,
    ToolHookContext,
    ToolHookPoint,
)
from flink_agents.api.metric_group import MetricGroup
from flink_agents.api.resource import ResourceType
from flink_agents.api.runner_context import Outcome
from flink_agents.api.tools import InjectedArg
from flink_agents.api.tools.tool import Tool, ToolType
from flink_agents.api.tools.tool_response import ToolResponse
from flink_agents.api.yaml.loader import build_agents
from flink_agents.plan.actions.tool_call_action import process_tool_request
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.subagent_constants import TOOL_NAME_PREFIX
from flink_agents.plan.tests.actions.test_tool_call_action import _Context, _request
from flink_agents.plan.tests.actions.test_tool_call_action_subagent import (
    _RecordingSubagentSetup,
)
from flink_agents.plan.tools.async_tool import AsyncTool, ToolCallContext
from flink_agents.plan.tools.hooked_tool import HookedTool
from flink_agents.runtime.async_future import SchedulableFuture
from flink_agents.runtime.resource_cache import ResourceCache
from flink_agents.runtime.tool_hooks import java_tool_hook


class HookAgent(Agent):
    @hook
    @staticmethod
    def check(ctx: ToolHookContext) -> ToolHookContext:
        kwargs = dict(ctx.request.kwargs)
        if kwargs["order_id"] == "cached":
            return ctx.with_result(None)
        if kwargs["order_id"] == "denied":
            return ctx.reject("denied by policy")
        kwargs["order_id"] = kwargs["order_id"].upper()
        return ctx.with_request(replace(ctx.request, kwargs=kwargs))

    @hook
    @staticmethod
    def tag(ctx: ToolHookContext) -> ToolHookContext:
        return ctx.with_result(f"{ctx.result}:tag")

    @tool(
        pre_hooks=["check"],
        post_hooks=["tag"],
        injected_args={"tenant_id": InjectedArg.from_config("tenant_id")},
    )
    @staticmethod
    def query_order(order_id: str, tenant_id: str) -> str:
        return f"{tenant_id}:{order_id}"


def child_tag(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.with_result(f"{ctx.result}:child")


def reject_with_reason(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.reject(ctx.request.kwargs.get("reason"))


def invalid_post(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.reject("too late")


def cache_for(agent, parent=None):
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    plan = AgentPlan.model_validate_json(plan.model_dump_json(serialize_as_any=True))
    return ResourceCache(
        plan.resource_providers, parent=parent, hook_bindings=plan.hook_bindings
    )


class OtherHookContext(HookContext):
    pass


def other_hook(ctx: OtherHookContext) -> OtherHookContext:
    return ctx


def test_context_cannot_be_constructed_by_callers() -> None:
    with pytest.raises(TypeError):
        ToolHookContext()
    with pytest.raises(TypeError):
        ToolHookContext(request=None, result="cached")


def test_incompatible_hook_context_is_rejected_at_resolution() -> None:
    agent = HookAgent().add_resource(
        "other", ResourceType.HOOK, Hook.from_callable(other_hook)
    )
    agent.add_hooks(
        ResourceType.TOOL,
        "query_order",
        hook_point=ToolHookPoint.PRE_CALL,
        hooks=["other"],
    )
    with pytest.raises(TypeError, match="Incompatible context type"):
        cache_for(agent).get_resource("query_order", ResourceType.TOOL)


def test_scoped_hook_execution() -> None:
    root = cache_for(HookAgent())
    child = Agent().add_resource(
        "add_child_tag", ResourceType.HOOK, Hook.from_callable(child_tag)
    )
    child.add_hooks(
        ResourceType.TOOL,
        "query_order",
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["add_child_tag"],
    )
    scoped = cache_for(child, root)
    tool = scoped.get_resource("query_order", ResourceType.TOOL)
    assert scoped.get_resource("query_order", ResourceType.TOOL) is tool
    assert tool.call(order_id="a", tenant_id="t") == "t:A:tag:child"
    assert tool.call(order_id="cached") == "None:tag:child"
    with pytest.raises(CallRejectedError, match="denied by policy"):
        tool.call(order_id="denied")
    scoped.close()
    assert (
        root.get_resource("query_order", ResourceType.TOOL).call(
            order_id="b", tenant_id="t"
        )
        == "t:B:tag"
    )


def test_post_hooks_see_independent_snapshots_of_effective_arguments() -> None:
    class MutatingTool(Tool):
        def tool_type(self) -> ToolType:
            return ToolType.FUNCTION

        def call(self, filters: dict, *, options: list) -> str:
            assert filters["regions"] == ["effective"]
            filters["regions"].append("tool")
            options.append("tool")
            return "executed"

    def prepare(ctx: ToolHookContext) -> ToolHookContext:
        ctx.request.args[0]["regions"].append("effective")
        return ctx

    def first(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.result == "executed"
        assert ctx.request.args[0]["regions"] == ["effective"]
        assert ctx.request.kwargs["options"] == []
        ctx.request.kwargs["options"] = ["replacement"]
        ctx.request.args[0]["regions"].append("first")
        ctx.request.kwargs["options"].append("first")
        return ctx.with_result("updated")

    def second(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.args == ({"regions": ["effective"]},)
        assert ctx.request.kwargs == {"options": []}
        return ctx

    filters = {"regions": []}
    options = []
    wrapped = HookedTool("search", MutatingTool(), (prepare,), (first, second))
    assert wrapped.call(filters, options=options) == "updated"
    assert filters["regions"] == ["effective", "tool"]
    assert options == ["tool"]


@pytest.mark.parametrize("invalid", [object(), {1: "key"}, float("nan")])
def test_only_post_hooks_require_json_before_execution(invalid: Any) -> None:
    calls = []

    class Echo(Tool):
        def tool_type(self) -> ToolType:
            return ToolType.FUNCTION

        def call(self, value: Any) -> Any:
            calls.append(value)
            return value

    def supply(ctx: ToolHookContext) -> ToolHookContext:
        return ctx.with_result("cached")

    def post(ctx: ToolHookContext) -> ToolHookContext:
        pytest.fail("unexpected post-hook")

    value = {"nested": invalid}
    for pre in [(), (supply,)]:
        with pytest.raises(ValueError, match="echo.*JSON arguments"):
            HookedTool("echo", Echo(), pre, (post,)).call(value=value)
    assert not calls
    assert HookedTool("echo", Echo(), (), ()).call(value=value) is value
    assert HookedTool("echo", Echo(), (supply,), ()).call(value=value) == "cached"


def test_hooked_tool_exposes_delegates_current_metric_group() -> None:
    tool = cache_for(HookAgent()).get_resource("query_order", ResourceType.TOOL)
    group = MagicMock(spec=MetricGroup)
    tool.set_metric_group(group)
    assert tool.metric_group is tool.delegate.metric_group is group
    other = MagicMock(spec=MetricGroup)
    tool.delegate.set_metric_group(other)
    assert tool.metric_group is other


@pytest.mark.parametrize(
    ("original", "updated", "expected"),
    [
        (("old",), {}, ("a", "b")),
        (("old", "old"), {"second": "new"}, ("a", "new")),
        ((), {"second": "new"}, ("a", "new")),
    ],
)
def test_java_hook_rewrites_optional_positional_only_arguments(
    original, updated, expected
) -> None:
    class OptionalTool(Tool):
        @classmethod
        def tool_type(cls) -> ToolType:
            return ToolType.FUNCTION

        def call(self, first: str = "a", second: str = "b", /) -> tuple[str, str]:
            return first, second

    delegate = OptionalTool()
    adapter = MagicMock()
    adapter.invokeJavaToolHook.return_value = {"name": "optional", "kwargs": updated}
    fn = JavaFunction(
        qualname="Hooks", method_name="rewrite", parameter_types=["Context"]
    )
    pre = java_tool_hook(adapter, fn, delegate)
    tool = HookedTool("optional", delegate, (pre,), ())
    assert tool.call(*original) == expected


class QueryOrderTool(Tool):
    def tool_type(self) -> ToolType:
        return ToolType.FUNCTION

    def call(self, order_id: str) -> str:
        return order_id


@pytest.mark.parametrize(("args", "kwargs"), [(("A",), {}), ((), {"order_id": "A"})])
def test_java_pre_hooks_can_exchange_an_extra_keyword(args, kwargs) -> None:
    def invoke(_cls, method: str, _types, data: dict) -> dict:
        params = data["kwargs"]
        if method == "addNote":
            assert params == {"order_id": "A"}
            params["note"] = "checked"
        else:
            assert params.pop("note") == "checked"
        return data

    delegate = QueryOrderTool()
    adapter = MagicMock()
    adapter.invokeJavaToolHook.side_effect = invoke
    hooks = tuple(
        java_tool_hook(
            adapter,
            JavaFunction(
                qualname="Hooks", method_name=name, parameter_types=["Context"]
            ),
            delegate,
        )
        for name in ("addNote", "consumeNote")
    )
    wrapped = HookedTool("query_order", delegate, hooks, ())
    assert wrapped.call(*args, **kwargs) == "A"
    assert adapter.invokeJavaToolHook.call_count == 2


def test_java_pre_hook_rejects_duplicate_argument_before_crossing_bridge() -> None:
    delegate = QueryOrderTool()
    adapter = MagicMock()
    fn = JavaFunction(
        qualname="Hooks", method_name="check", parameter_types=["Context"]
    )
    pre = java_tool_hook(adapter, fn, delegate)
    with pytest.raises(HookExecutionError) as caught:
        HookedTool("query_order", delegate, (pre,), ()).call("A", order_id="B")
    assert isinstance(caught.value.__cause__, TypeError)
    assert "multiple values for argument 'order_id'" in str(caught.value.__cause__)
    adapter.invokeJavaToolHook.assert_not_called()


@pytest.mark.parametrize("stage", ["pre", "post"])
@pytest.mark.parametrize("args", [("pos",), ()], ids=["explicit", "default"])
def test_java_hook_rejects_keyword_named_after_positional_only_parameter(
    stage: str, args: tuple[str, ...]
) -> None:
    calls = []

    class ExtraTool(Tool):
        @classmethod
        def tool_type(cls) -> ToolType:
            return ToolType.FUNCTION

        def call(self, value: str = "default", /, **extra: str) -> str:
            calls.append((value, extra))
            return value

    delegate = ExtraTool()
    adapter = MagicMock()
    fn = JavaFunction(
        qualname="Hooks", method_name="check", parameter_types=["Context"]
    )
    hooks = (java_tool_hook(adapter, fn, delegate),)
    tool = HookedTool(
        "extra",
        delegate,
        hooks if stage == "pre" else (),
        hooks if stage == "post" else (),
    )

    with pytest.raises(HookExecutionError) as caught:
        tool.call(*args, value="extra")

    cause = caught.value.__cause__
    assert isinstance(cause, ValueError)
    assert str(cause) == (
        "Cannot pass tool arguments to a Java hook: keyword argument 'value' "
        "conflicts with the positional-only parameter of the same name."
    )
    adapter.invokeJavaToolHook.assert_not_called()
    original_value = args[0] if args else "default"
    assert calls == ([(original_value, {"value": "extra"})] if stage == "post" else [])


def test_child_inherits_hooks_on_subagent_tool() -> None:
    target = TOOL_NAME_PREFIX + "reviewer"
    parent = HookAgent()
    parent.add_hooks(
        ResourceType.TOOL, target, hook_point=ToolHookPoint.PRE_CALL, hooks=["check"]
    )
    child = Agent().add_resource(
        "tag", ResourceType.HOOK, Hook.from_callable(child_tag)
    )
    child.add_hooks(
        ResourceType.TOOL, target, hook_point=ToolHookPoint.POST_CALL, hooks=["tag"]
    )
    root = cache_for(parent)
    setup = _RecordingSubagentSetup(description="Reviewer")
    root.put("reviewer", ResourceType.AGENT, setup)
    cache = cache_for(child, root)
    cache.validate_tool_hooks()
    tool = cache.get_resource(target, ResourceType.TOOL)
    assert cache.get_resource_context().get_subagent_tool("reviewer") is tool

    async def run() -> Any:
        future = await tool.call_async(
            MagicMock(), ToolCallContext(), order_id="cached"
        )
        return await future

    assert asyncio.run(run()) == "None:child"
    assert setup.prompts == []


def test_missing_rejection_reason_stops_tool_execution(monkeypatch) -> None:
    agent = HookAgent().add_resource(
        "deny", ResourceType.HOOK, Hook.from_callable(reject_with_reason)
    )
    agent.add_hooks(
        ResourceType.TOOL,
        "query_order",
        hook_point=ToolHookPoint.PRE_CALL,
        hooks=["deny"],
    )
    tool = cache_for(agent).get_resource("query_order", ResourceType.TOOL)
    monkeypatch.setattr(
        type(tool.delegate), "call", lambda *a, **kw: pytest.fail("tool was executed")
    )
    with pytest.raises(HookExecutionError) as caught:
        tool.call(order_id="x", tenant_id="t")
    assert isinstance(caught.value.__cause__, TypeError)


def test_post_failure_preserves_cause() -> None:
    agent = HookAgent().add_resource(
        "bad", ResourceType.HOOK, Hook.from_callable(invalid_post)
    )
    agent.add_hooks(
        ResourceType.TOOL,
        "query_order",
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["bad"],
    )
    with pytest.raises(HookExecutionError) as caught:
        cache_for(agent).get_resource("query_order", ResourceType.TOOL).call(
            order_id="cached"
        )
    assert isinstance(caught.value.__cause__, ValueError)


def test_action_injects_parameters_before_hooks_and_reuses_durable_result(
    monkeypatch,
) -> None:
    tool = cache_for(HookAgent()).get_resource("query_order", ResourceType.TOOL)
    ctx = _Context()
    lookup = ctx.get_resource
    ctx.get_resource = lambda n, t: tool if t == ResourceType.TOOL else lookup(n, t)
    event = _request(
        "model",
        [
            {
                "id": "call",
                "function": {"name": "query_order", "arguments": {"order_id": "abc"}},
            }
        ],
    )
    journal = {}

    def execute(func, *args: Any, durable_id, **kwargs: Any) -> Any:
        if durable_id not in journal:
            journal[durable_id] = func(*args, **kwargs)
        return journal[durable_id]

    ctx.durable_execute = execute
    asyncio.run(process_tool_request(event, ctx))
    assert ctx.sent_events[-1].responses["call"].get_text() == "tenant-1:ABC:tag"
    monkeypatch.setattr(
        type(tool),
        "call",
        lambda *args, **kwargs: pytest.fail("replay re-entered tool wrapper"),
    )
    asyncio.run(process_tool_request(event, ctx))
    assert ctx.sent_events[-1].responses["call"].get_text() == "tenant-1:ABC:tag"


def test_yaml_declares_hooks(tmp_path) -> None:
    path = tmp_path / "agent.yaml"
    path.write_text(f"""agents:
  - name: test
    hooks:
      - {{name: suffix, function: '{__name__}:child_tag'}}
    tools:
      - {{name: search, function: '{__name__}:HookAgent.query_order', post_hooks: [suffix]}}
""")
    agents, _, _ = build_agents(path)
    assert (
        cache_for(agents["test"])
        .get_resource("search", ResourceType.TOOL)
        .call(order_id="1", tenant_id="t")
        == "t:1:child"
    )


def test_discovered_tool_is_wrapped_after_registration() -> None:
    agent = HookAgent().add_hooks(
        ResourceType.TOOL, "remote", hook_point=ToolHookPoint.POST_CALL, hooks=["tag"]
    )
    cache = cache_for(agent)
    with pytest.raises(ValueError, match="remote"):
        cache.validate_tool_hooks()
    cache.put(
        "remote",
        ResourceType.TOOL,
        cache.get_resource("query_order", ResourceType.TOOL).delegate,
    )
    cache.validate_tool_hooks()
    assert (
        cache.get_resource("remote", ResourceType.TOOL).call(
            order_id="a", tenant_id="t"
        )
        == "t:a:tag"
    )


def test_async_tool_preserves_future_and_short_circuit() -> None:
    class AsyncEcho(Tool, AsyncTool):
        def tool_type(self) -> ToolType:
            return ToolType.FUNCTION

        def call(self, **kwargs: Any) -> Any:
            pytest.fail("unexpected sync call")

        async def call_async(
            self, ctx, call_context, /, **kwargs: Any
        ) -> SchedulableFuture:
            assert "invalid" not in kwargs
            future = SchedulableFuture(ctx)

            result = Outcome.success(kwargs["order_id"])
            if "steps" in kwargs:
                loop = asyncio.get_running_loop()
                loop.call_soon(kwargs["steps"].append, "tool")
                loop.call_soon(future._complete, result)
            else:
                future._complete(result)
            return future

    agent = HookAgent()
    for point, name in [
        (ToolHookPoint.PRE_CALL, "check"),
        (ToolHookPoint.POST_CALL, "tag"),
    ]:
        agent.add_hooks(ResourceType.TOOL, "async", hook_point=point, hooks=[name])
    cache = cache_for(agent)
    cache.put("async", ResourceType.TOOL, AsyncEcho())
    wrapped = cache.get_resource("async", ResourceType.TOOL)

    async def run(value, **extra: Any) -> tuple:
        future = await wrapped.call_async(
            MagicMock(), ToolCallContext(), order_id=value, **extra
        )
        return await future, await future

    assert asyncio.run(run("one")) == ("ONE:tag", "ONE:tag")
    assert asyncio.run(run("cached")) == ("None:tag", "None:tag")
    with pytest.raises(ValueError, match="async.*JSON arguments"):
        asyncio.run(run("one", invalid=object()))

    def prepare(ctx: ToolHookContext) -> ToolHookContext:
        ctx.request.kwargs["steps"].append("pre")
        return ctx

    def check_snapshot(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.kwargs["steps"] == ["pre"]
        return ctx.with_result("checked")

    async def check_pending() -> None:
        steps = []
        snapshot_tool = type(wrapped)(
            "async", wrapped.delegate, (prepare,), (check_snapshot,)
        )
        future = await snapshot_tool.call_async(
            MagicMock(), ToolCallContext(), order_id="one", steps=steps
        )
        assert steps == ["pre"]
        await asyncio.sleep(0)
        assert steps == ["pre", "tool"]
        assert await future == "checked"

    asyncio.run(check_pending())

    wrapped = type(wrapped)(
        "async",
        wrapped.delegate,
        wrapped._pre,
        wrapped._post,
        requires_tool_response=True,
    )
    for value, kind in [("one", "str"), ("cached", "NoneType")]:
        with pytest.raises(TypeError, match=f"ToolResponse result, got {kind}"):
            asyncio.run(run(value))


@pytest.mark.parametrize("stage", [ToolHookPoint.PRE_CALL, ToolHookPoint.POST_CALL])
@pytest.mark.parametrize(
    ("order_id", "actual_type"), [("normal", "str"), ("cached", "NoneType")]
)
def test_java_binding_requires_tool_response(stage, order_id, actual_type) -> None:
    parent = HookAgent()
    parent.add_resource(
        "foreign",
        ResourceType.HOOK,
        Hook(
            func=JavaFunction(
                qualname="Hooks", method_name="check", parameter_types=["Context"]
            )
        ),
    )
    parent.add_hooks(
        ResourceType.TOOL, "query_order", hook_point=stage, hooks=["foreign"]
    )
    cache = cache_for(parent)
    adapter = MagicMock()
    adapter.invokeJavaToolHook.side_effect = lambda *args: args[-1]
    cache.set_java_resource_adapter(adapter)
    child = Agent().add_resource(
        "suffix", ResourceType.HOOK, Hook.from_callable(child_tag)
    )
    child.add_hooks(
        ResourceType.TOOL,
        "query_order",
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["suffix"],
    )
    tool = cache_for(child, cache).get_resource("query_order", ResourceType.TOOL)
    with pytest.raises(
        TypeError, match=f"'query_order'.*ToolResponse result, got {actual_type}"
    ):
        tool.call(order_id=order_id, tenant_id="t")
    assert adapter.invokeJavaToolHook.call_count == (
        stage == ToolHookPoint.PRE_CALL and order_id == "normal"
    )


def test_java_bound_chain_checks_each_python_post_result() -> None:
    tool = cache_for(HookAgent()).get_resource("query_order", ResourceType.TOOL)
    stop = MagicMock()
    wrapped = HookedTool(
        "query_order",
        tool.delegate,
        (lambda ctx: ctx.with_result(ToolResponse.text("cached")),),
        (child_tag, stop),
        requires_tool_response=True,
    )
    with pytest.raises(TypeError, match="ToolResponse result, got str"):
        wrapped.call()
    stop.assert_not_called()
