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
from collections.abc import Callable
from concurrent.futures import CancelledError
from copy import copy
from types import MappingProxyType
from typing import Any
from unittest.mock import MagicMock

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.decorators import hook, tool
from flink_agentic_streams.api.function import JavaFunction as ApiJavaFunction
from flink_agentic_streams.api.hooks import (
    CallRejectedError,
    Hook,
    HookContext,
    HookExecutionError,
    HookTarget,
    ToolCallRequest,
    ToolHookContext,
    ToolHookPoint,
)
from flink_agentic_streams.api.metric_group import MetricGroup
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import Outcome
from flink_agentic_streams.api.tools import InjectedArg
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agentic_streams.api.tools.tool_response import ToolResponse
from flink_agentic_streams.api.yaml.loader import build_agents
from flink_agentic_streams.plan.actions.tool_call_action import process_tool_request
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.exceptions import UncapturableException
from flink_agentic_streams.plan.function import JavaFunction, PythonFunction
from flink_agentic_streams.plan.hook import Hook as PlanHook
from flink_agentic_streams.plan.hooks import _ToolHookContext
from flink_agentic_streams.plan.resource.java.java_resource_wrapper import (
    CallableJavaMCPTool,
)
from flink_agentic_streams.plan.subagent_constants import TOOL_NAME_PREFIX
from flink_agentic_streams.plan.tests.actions.test_tool_call_action import (
    _Context,
    _request,
)
from flink_agentic_streams.plan.tests.actions.test_tool_call_action_subagent import (
    _RecordingSubagentSetup,
)
from flink_agentic_streams.plan.tests.tools.test_vector_store_search_tool_execution import (
    _make_tool as _make_vector_tool,
)
from flink_agentic_streams.plan.tools.async_tool import AsyncTool, ToolCallContext
from flink_agentic_streams.plan.tools.bash import bash_tool
from flink_agentic_streams.plan.tools.function_tool import FunctionTool
from flink_agentic_streams.plan.tools.hooked_tool import HookedTool
from flink_agentic_streams.runtime.async_future import SchedulableFuture
from flink_agentic_streams.runtime.resource_cache import ResourceCache
from flink_agentic_streams.runtime.skill.skill_tools import LoadSkillTool


class HookAgent(Agent):
    @hook
    @staticmethod
    def check(ctx: ToolHookContext) -> ToolHookContext:
        kwargs = dict(ctx.request.kwargs)
        if kwargs["order_id"] == "cached":
            return ctx.set_result(ToolResponse.text("cached"))
        if kwargs["order_id"] == "denied":
            return ctx.reject_tool_call("denied by policy")
        kwargs["order_id"] = kwargs["order_id"].upper()
        return ctx.replace_arguments(args=ctx.request.args, kwargs=kwargs)

    @hook
    @staticmethod
    def tag(ctx: ToolHookContext) -> ToolHookContext:
        return ctx.set_result(ToolResponse.text(f"{ctx.result.get_text()}:tag"))

    @tool(
        pre_hooks=["check"],
        post_hooks=["tag"],
        injected_args={"tenant_id": InjectedArg.from_config("tenant_id")},
    )
    @staticmethod
    def query_order(order_id: str, tenant_id: str) -> str:
        return f"{tenant_id}:{order_id}"


def _java_tool_hook(
    adapter, delegate, method="check"
) -> Callable[[ToolHookContext], ToolHookContext]:
    fn = JavaFunction(qualname="Hooks", method_name=method, parameter_types=["Context"])
    hook = PlanHook(function=fn)
    hook.set_java_resource_adapter(adapter)
    return hook.for_tool(delegate)


def child_tag(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.set_result(ToolResponse.text(f"{ctx.result.get_text()}:child"))


def reject_with_reason(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.reject_tool_call(ctx.request.kwargs.get("reason"))


def invalid_post(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.reject_tool_call("too late")


def record_tool_name(ctx: ToolHookContext) -> ToolHookContext:
    ctx.result.metadata["tool_name"] = ctx.request.tool_name
    return ctx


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


def tag_all(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.set_result(ToolResponse.text(f"{ctx.result.get_text()}:all"))


def tag_named(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.set_result(ToolResponse.text(f"{ctx.result.get_text()}:named"))


def test_overlapping_targets_run_in_binding_order_once_per_match() -> None:
    agent = HookAgent()
    agent.add_resource("all", ResourceType.HOOK, Hook.from_callable(tag_all))
    agent.add_resource("named", ResourceType.HOOK, Hook.from_callable(tag_named))
    for target, name in (
        (HookTarget.all_tools(), "all"),
        (HookTarget.tools_matching("query"), "all"),
        (HookTarget.tools_matching("query_.*"), "tag"),
        (HookTarget.tools(["query_order", "other", "query_order"]), "named"),
    ):
        agent.add_hooks(target, hook_point=ToolHookPoint.POST_CALL, hooks=[name])
    cache = cache_for(agent)
    with pytest.raises(ValueError, match="other"):
        cache.validate_tool_hooks()
    cache.put(
        "other",
        ResourceType.TOOL,
        cache._get_resource("query_order", ResourceType.TOOL),
    )
    cache.validate_tool_hooks()
    tool = cache.get_resource("query_order", ResourceType.TOOL)
    assert tool.call(order_id="a", tenant_id="t").get_text() == "t:A:tag:all:tag:named"
    other = cache.get_resource("other", ResourceType.TOOL)
    assert other.call(order_id="a", tenant_id="t").get_text() == "t:a:all:named"


def test_missing_mcp_server_fails_at_initialization() -> None:
    agent = HookAgent().add_hooks(
        HookTarget.mcp_tools("missing"),
        hook_point=ToolHookPoint.PRE_CALL,
        hooks=["check"],
    )
    cache = cache_for(agent)
    with pytest.raises(ValueError, match="Unknown MCP server.*missing"):
        cache.validate_tool_hooks()


def test_unsupported_tool_hook_point_fails_at_initialization() -> None:
    agent = HookAgent()
    agent.add_hooks(
        HookTarget.tools(["query_order"]), hook_point="pre-call", hooks=["check"]
    )
    with pytest.raises(ValueError, match="pre-call.*query_order"):
        cache_for(agent)


def test_incompatible_hook_context_is_rejected_at_initialization() -> None:
    agent = HookAgent().add_resource(
        "other", ResourceType.HOOK, Hook.from_callable(other_hook)
    )
    agent.add_hooks(
        HookTarget.tools(["query_order"]),
        hook_point=ToolHookPoint.PRE_CALL,
        hooks=["other"],
    )
    cache = cache_for(agent)
    with pytest.raises(TypeError, match="Incompatible context type"):
        cache.validate_tool_hooks()


def copy_context(ctx: ToolHookContext) -> ToolHookContext:
    return copy(ctx)


def test_plan_hook_must_return_supplied_context() -> None:
    hook = PlanHook(function=PythonFunction.from_callable(copy_context))
    ctx = _ToolHookContext(ToolCallRequest("search", (), {}))
    with pytest.raises(HookExecutionError, match="return the supplied context"):
        hook.call(ctx)


def test_rejection_is_final() -> None:
    ctx = _ToolHookContext(ToolCallRequest("search", (), {}))
    assert ctx.reject_tool_call("denied") is ctx
    with pytest.raises(ValueError, match="already been rejected"):
        ctx.replace_arguments()
    with pytest.raises(ValueError, match="already been rejected"):
        ctx.set_result(ToolResponse.text("cached"))
    with pytest.raises(ValueError, match="already been rejected"):
        ctx.reject_tool_call("other")
    assert ctx._rejection == "denied"
    assert ctx.result is None


def test_scoped_hook_execution() -> None:
    root = cache_for(HookAgent())
    child = Agent().add_resource(
        "add_child_tag", ResourceType.HOOK, Hook.from_callable(child_tag)
    )
    child.add_hooks(
        HookTarget.tools(["query_order"]),
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["add_child_tag"],
    )
    scoped = cache_for(child, root)
    root.validate_tool_hooks()
    scoped.validate_tool_hooks()
    assert not root._cache.get(ResourceType.TOOL)
    assert not scoped._cache.get(ResourceType.TOOL)
    tool = scoped.get_resource("query_order", ResourceType.TOOL)
    assert scoped.get_resource("query_order", ResourceType.TOOL) is tool
    assert tool.call(order_id="a", tenant_id="t").get_text() == "t:A:tag:child"
    assert tool.call(order_id="cached").get_text() == "cached:tag:child"
    with pytest.raises(CallRejectedError, match="denied by policy"):
        tool.call(order_id="denied")

    local = QueryOrderTool()
    scoped.put("query_order", ResourceType.TOOL, local)
    replacement = scoped.get_resource("query_order", ResourceType.TOOL)
    assert replacement.delegate is local
    assert replacement.call(order_id="denied").get_text() == "denied:child"
    scoped.close()
    assert (
        root.get_resource("query_order", ResourceType.TOOL)
        .call(order_id="b", tenant_id="t")
        .get_text()
        == "t:B:tag"
    )


@pytest.mark.parametrize(
    ("arguments", "expected"),
    [
        ({"args": ("new",), "kwargs": {"flag": True}}, (("new",), {"flag": True})),
        ({"args": ("new",)}, (("new",), {})),
        ({"kwargs": {"flag": True}}, ((), {"flag": True})),
        ({}, ((), {})),
    ],
)
def test_argument_replacement_preserves_target(arguments, expected) -> None:
    class Echo(Tool):
        def tool_type(self) -> ToolType:
            return ToolType.FUNCTION

        def call(self, *args: Any, **kwargs: Any) -> Any:
            assert (args, kwargs) == expected
            return "ok"

    def prepare(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.replace_arguments(**arguments) is ctx
        assert ctx.request.tool_name == "search"
        assert (ctx.request.args, ctx.request.kwargs) == expected
        with pytest.raises(AttributeError):
            ctx.request = ctx.request
        with pytest.raises(AttributeError):
            ctx.result = ToolResponse.text("invalid")
        return ctx

    def finish(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.tool_name == "search"
        with pytest.raises(ValueError, match="Can only replace arguments before"):
            ctx.replace_arguments()
        return ctx

    metadata = ToolMetadata(name="search", description="", args_schema={})
    wrapped = HookedTool(Echo(metadata=metadata), (prepare,), (finish,))
    assert wrapped.call("old", old=True).get_text() == "ok"


@pytest.mark.parametrize(
    "kwargs", [{"order_id": "a"}, MappingProxyType({"order_id": "a"})]
)
def test_replaced_kwargs_are_mutable_and_independent(kwargs) -> None:
    def replace(ctx: ToolHookContext) -> ToolHookContext:
        return ctx.replace_arguments(kwargs=kwargs)

    def update(ctx: ToolHookContext) -> ToolHookContext:
        ctx.request.kwargs["order_id"] = "b"
        return ctx

    wrapped = HookedTool(QueryOrderTool(), (replace, update), ())
    assert wrapped.call() == "b"
    assert kwargs["order_id"] == "a"


def test_hooks_isolate_caller_arguments_and_post_hook_snapshots() -> None:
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
        assert ctx.result.get_text() == "executed"
        assert ctx.request.args[0]["regions"] == ["effective"]
        assert ctx.request.kwargs["options"] == []
        ctx.request.kwargs["options"] = ["replacement"]
        ctx.request.args[0]["regions"].append("first")
        ctx.request.kwargs["options"].append("first")
        assert ctx.set_result(ToolResponse.text("updated")) is ctx
        return ctx

    def second(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.args == ({"regions": ["effective"]},)
        assert ctx.request.kwargs == {"options": []}
        return ctx

    filters = {"regions": []}
    options = []
    wrapped = HookedTool(MutatingTool(), (prepare,), (first, second))
    assert wrapped.call(filters, options=options).get_text() == "updated"
    assert filters["regions"] == []
    assert options == []

    def reject(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.args[0]["regions"] == ["effective"]
        ctx.request.kwargs["options"].append("rejected")
        return ctx.reject_tool_call("denied")

    with pytest.raises(CallRejectedError, match="denied"):
        HookedTool(MutatingTool(), (prepare, reject), ()).call(filters, options=options)
    assert filters["regions"] == []
    assert options == []


@pytest.mark.parametrize("invalid", [object(), {1: "key"}, float("nan")])
def test_hooks_require_json_before_execution(invalid: Any) -> None:
    calls = []

    class Echo(Tool):
        def tool_type(self) -> ToolType:
            return ToolType.FUNCTION

        def call(self, value: Any) -> Any:
            calls.append(value)
            return value

    def unexpected(ctx: ToolHookContext) -> ToolHookContext:
        pytest.fail("unexpected hook")

    value = {"nested": invalid}
    for pre, post in [((unexpected,), ()), ((), (unexpected,))]:
        with pytest.raises(ValueError, match="Tool None.*JSON arguments"):
            HookedTool(Echo(), pre, post).call(value=value)

    def replace(ctx: ToolHookContext) -> ToolHookContext:
        return ctx.replace_arguments(kwargs={"value": value})

    for post in [(), (unexpected,)]:
        with pytest.raises(ValueError, match="Tool None.*JSON arguments"):
            HookedTool(Echo(), (replace,), post).call(value="valid")
    assert not calls
    assert HookedTool(Echo(), (), ()).call(value=value) is value
    assert calls == [value]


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

        def call(self, first: str = "a", second: str = "b", /) -> str:
            assert (first, second) == expected
            return "ok"

    delegate = OptionalTool()
    adapter = MagicMock()
    adapter.invokeJavaToolHook.return_value = {"name": None, "kwargs": updated}
    pre = _java_tool_hook(adapter, delegate, "rewrite")
    tool = HookedTool(delegate, (pre,), ())
    assert tool.call(*original) == "ok"


def test_java_pre_hook_isolates_nested_positional_defaults() -> None:
    defaults = {"tags": []}

    class SearchTool(Tool):
        @classmethod
        def tool_type(cls) -> ToolType:
            return ToolType.FUNCTION

        def call(self, options=defaults, limit=5, /) -> tuple[list[str], int]:
            return options["tags"], limit

    def add_tag(ctx: ToolHookContext) -> ToolHookContext:
        ctx.request.args[0]["tags"].append("new")
        return ctx

    delegate = SearchTool()
    adapter = MagicMock()
    adapter.invokeJavaToolHook.return_value = {"kwargs": {"limit": 10}}
    pre = _java_tool_hook(adapter, delegate)
    tool = HookedTool(delegate, (pre, add_tag), ())
    assert tool.call() == (["new"], 10)
    assert tool.call() == (["new"], 10)
    assert defaults == {"tags": []}


def _find(query: str, limit: int = 5, /) -> str:
    return f"{query}:{limit}"


def test_java_pre_hook_supplies_positional_only_function_argument() -> None:
    delegate = FunctionTool(func=PythonFunction.from_callable(_find))
    adapter = MagicMock()
    adapter.invokeJavaToolHook.return_value = {"kwargs": {"query": "a", "limit": 10}}
    pre = _java_tool_hook(adapter, delegate)
    assert HookedTool(delegate, (pre,), ()).call("a") == "a:10"


def test_java_pre_hook_cannot_skip_required_positional_only_argument() -> None:
    delegate = FunctionTool(func=PythonFunction.from_callable(_find))
    adapter = MagicMock()
    adapter.invokeJavaToolHook.return_value = {"kwargs": {"limit": 10}}
    pre = _java_tool_hook(adapter, delegate)
    with pytest.raises(HookExecutionError) as caught:
        HookedTool(delegate, (pre,), ()).call("a")
    assert "Missing required positional-only argument: query" in str(
        caught.value.__cause__
    )


def _search(query: str, /) -> str:
    return query


def test_callback_cannot_undo_rejection_by_returning_a_copy() -> None:
    delegate = MagicMock(spec=Tool, metadata=None, resource_context=None)

    def reject(ctx: ToolHookContext) -> ToolHookContext:
        previous = copy(ctx)
        ctx.reject_tool_call("blocked")
        return previous

    with pytest.raises(HookExecutionError, match="return the supplied context"):
        HookedTool(delegate, (reject,), ()).call()
    delegate.call.assert_not_called()


@pytest.mark.parametrize("response", [{}, {"result": None}, {"result": "raw"}])
def test_java_post_hook_requires_a_response(response: dict) -> None:
    delegate = FunctionTool(func=PythonFunction.from_callable(_search))
    adapter = MagicMock()
    adapter.invokeJavaToolHook.return_value = response
    post = _java_tool_hook(adapter, delegate)
    stop = MagicMock()
    with pytest.raises(HookExecutionError) as caught:
        HookedTool(delegate, (), (post, stop)).call("flink")
    assert "Hook result must be a ToolResponse" in str(caught.value.__cause__)
    stop.assert_not_called()


@pytest.mark.parametrize("positional", [False, True], ids=["keyword", "positional"])
@pytest.mark.parametrize("vector", [False, True], ids=["function", "vector"])
def test_java_hooks_preserve_tool_argument_form(positional, vector):
    if vector:
        delegate, store, _ = _make_vector_tool([])
    else:
        delegate = FunctionTool(func=PythonFunction.from_callable(_search))
    adapter = MagicMock()

    def invoke(_cls, _method, _types, data: dict) -> dict:
        if "result" not in data:
            assert data["kwargs"] == {"query": "flink"}
            data["kwargs"]["query"] = "FLINK"
        else:
            assert data["kwargs"] == {"query": "FLINK"}
        return data

    def check(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.args == (("FLINK",) if positional else ())
        assert ctx.request.kwargs == ({} if positional else {"query": "FLINK"})
        return ctx

    adapter.invokeJavaToolHook.side_effect = invoke
    java = _java_tool_hook(adapter, delegate)
    tool = HookedTool(delegate, (java, check), (java, check))
    result = tool.call("flink") if positional else tool.call(query="flink")
    assert adapter.invokeJavaToolHook.call_count == 2
    if vector:
        assert store.query.call_args.args[0].query_text == "FLINK"
    else:
        assert result.get_text() == "FLINK"


@pytest.mark.parametrize(
    ("args", "kwargs", "updated", "expected_args", "expected_kwargs"),
    [
        (({"x": 0},), {"x": 1}, {"x": 2}, ({"x": 0},), {"x": 2}),
        (({"x": 0},), {"x": 1}, {}, (), {}),
        (({"x": 1}, {"x": 0}), {}, {"x": 2}, ({"x": 2}, {"x": 0}), {}),
    ],
)
def test_java_hook_binds_effective_mcp_arguments(
    args, kwargs, updated, expected_args, expected_kwargs
):
    adapter = MagicMock()
    delegate = CallableJavaMCPTool(
        metadata=ToolMetadata(name="echo", description="Echo", args_schema={}),
        j_tool=object(),
        adapter=adapter,
        execution_metadata={},
    )
    adapter.invokeToolInstance.return_value = ToolResponse.text("ok")
    delegate.call(*args, **kwargs)
    adapter.invokeToolInstance.assert_called_once_with(delegate.j_tool, {"x": 1})

    def invoke(_cls, _method, _types, data: dict) -> dict:
        assert data["kwargs"] == {"x": 1}
        return {**data, "kwargs": updated}

    def check(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.args == expected_args
        assert ctx.request.kwargs == expected_kwargs
        return ctx

    adapter.invokeJavaToolHook.side_effect = invoke
    java = _java_tool_hook(adapter, delegate)
    HookedTool(delegate, (java, check), ()).call(*args, **kwargs)
    adapter.invokeToolInstance.assert_called_with(delegate.j_tool, updated)


@pytest.mark.parametrize("key", ["command", "name", "query"])
@pytest.mark.parametrize("with_pre", [False, True], ids=["post_only", "pre_and_post"])
def test_java_hooks_ignore_extra_builtin_arguments(key, with_pre, monkeypatch):
    if key == "command":
        delegate = bash_tool.BashTool()
        operation = MagicMock(return_value="blocked")
        monkeypatch.setattr(bash_tool, "validate_command", operation)
    elif key == "name":
        delegate = LoadSkillTool()
        manager = MagicMock()
        manager.get_skill.return_value.content = "skill"
        manager.get_skill_dir.return_value = None
        monkeypatch.setattr(LoadSkillTool, "_get_skill_manager", lambda self: manager)
        operation = manager.get_skill
    else:
        delegate, store, _ = _make_vector_tool([])
        operation = store.query

    adapter = MagicMock()
    effective = "updated" if with_pre else "example"

    def invoke(_cls, _method, _types, data: dict) -> dict:
        assert data["kwargs"] == {key: effective if "result" in data else "example"}
        if "result" not in data:
            data["kwargs"][key] = "updated"
        return data

    def check(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.args == (effective, "ignored")
        assert not ctx.request.kwargs
        return ctx

    adapter.invokeJavaToolHook.side_effect = invoke
    java = _java_tool_hook(adapter, delegate)
    tool = HookedTool(delegate, (java, check) if with_pre else (), (java, check))
    tool.call("example", "ignored")
    operation.assert_called_once()
    argument = operation.call_args.args[0]
    assert (argument.query_text if key == "query" else argument) == effective
    assert adapter.invokeJavaToolHook.call_count == (2 if with_pre else 1)


def test_removing_first_builtin_argument_does_not_promote_ignored_value():
    delegate, store, _ = _make_vector_tool([])
    adapter = MagicMock()
    adapter.invokeJavaToolHook.side_effect = lambda *args: {**args[-1], "kwargs": {}}
    java = _java_tool_hook(adapter, delegate)

    def replace(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.args == ()
        return ctx.replace_arguments(kwargs={"query": "replacement"})

    HookedTool(delegate, (java, replace), ()).call("example", "ignored")
    assert store.query.call_args.args[0].query_text == "replacement"


class QueryOrderTool(Tool):
    def tool_type(self) -> ToolType:
        return ToolType.FUNCTION

    def call(self, order_id: str) -> str:
        return order_id


@pytest.mark.parametrize("name", ["query_order", None])
def test_binding_uses_alias_but_context_uses_tool_name(name) -> None:
    agent = Agent().add_resource(
        "record", ResourceType.HOOK, Hook.from_callable(record_tool_name)
    )
    agent.add_hooks(
        HookTarget.tools(["alias"]),
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["record"],
    )
    metadata = ToolMetadata(name=name, description="", args_schema={}) if name else None
    cache = cache_for(agent)
    try:
        cache.put("alias", ResourceType.TOOL, QueryOrderTool(metadata=metadata))
        cache.validate_tool_hooks()
        wrapped = cache.get_resource("alias", ResourceType.TOOL)
        response = wrapped.call(order_id="ok")
        assert response.get_text() == "ok"
        assert response.metadata["tool_name"] == name
        with pytest.raises(HookExecutionError, match=f"Hook failed for tool {name}"):
            HookedTool(wrapped.delegate, (), (invalid_post,)).call(order_id="ok")
    finally:
        cache.close()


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
        _java_tool_hook(adapter, delegate, name) for name in ("addNote", "consumeNote")
    )
    wrapped = HookedTool(delegate, hooks, ())
    assert wrapped.call(*args, **kwargs) == "A"
    assert adapter.invokeJavaToolHook.call_count == 2


@pytest.mark.parametrize(
    ("factory", "key"),
    [(QueryOrderTool, "order_id"), (LoadSkillTool, "name")],
)
def test_java_pre_hook_rejects_duplicate_argument_before_crossing_bridge(
    factory, key
) -> None:
    delegate = factory()
    adapter = MagicMock()
    pre = _java_tool_hook(adapter, delegate)
    with pytest.raises(HookExecutionError) as caught:
        HookedTool(delegate, (pre,), ()).call("A", **{key: "B"})
    assert isinstance(caught.value.__cause__, TypeError)
    assert f"multiple values for argument {key!r}" in str(caught.value.__cause__)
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
    hooks = (_java_tool_hook(adapter, delegate),)
    tool = HookedTool(
        delegate,
        hooks if stage == "pre" else (),
        hooks if stage == "post" else (),
    )

    with pytest.raises(HookExecutionError) as caught:
        tool.call(*args, value="extra")

    cause = caught.value.__cause__
    assert isinstance(cause, ValueError)
    assert (
        "keyword argument 'value' conflicts with the positional-only parameter"
        in str(cause)
    )
    adapter.invokeJavaToolHook.assert_not_called()
    original_value = args[0] if args else "default"
    assert calls == ([(original_value, {"value": "extra"})] if stage == "post" else [])


def test_child_inherits_hooks_on_subagent_tool() -> None:
    target = TOOL_NAME_PREFIX + "reviewer"
    parent = HookAgent()
    parent.add_hooks(
        HookTarget.tools([target]), hook_point=ToolHookPoint.PRE_CALL, hooks=["check"]
    )
    child = Agent().add_resource(
        "tag", ResourceType.HOOK, Hook.from_callable(child_tag)
    )
    child.add_hooks(
        HookTarget.all_tools(), hook_point=ToolHookPoint.POST_CALL, hooks=["tag"]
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

    assert asyncio.run(run()).get_text() == "cached:child"
    assert setup.prompts == []


def test_missing_rejection_reason_stops_tool_execution(monkeypatch) -> None:
    agent = HookAgent().add_resource(
        "deny", ResourceType.HOOK, Hook.from_callable(reject_with_reason)
    )
    agent.add_hooks(
        HookTarget.tools(["query_order"]),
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


def _failing_search(query: str) -> str:
    msg = f"Lookup failed for {query}"
    raise ValueError(msg)


def test_post_hooks_can_observe_or_replace_function_tool_failure() -> None:
    tool = FunctionTool(func=PythonFunction.from_callable(_failing_search))
    with pytest.raises(ValueError, match="Lookup failed for flink"):
        HookedTool(tool, (lambda ctx: ctx,), ()).call(query="flink")

    observed = []

    def audit(ctx: ToolHookContext) -> ToolHookContext:
        observed.append(ctx.result)
        return ctx

    failed = HookedTool(tool, (), (audit,)).call(query="flink")
    assert failed.is_error()
    assert failed.error_message == "Lookup failed for flink"
    assert observed == [failed]

    def recover(ctx: ToolHookContext) -> ToolHookContext:
        return ctx.set_result(ToolResponse.text("fallback"))

    recovered = HookedTool(tool, (), (audit, recover)).call(query="flink")
    assert recovered.get_text() == "fallback"
    assert observed == [failed, failed]


def test_post_hook_observes_failure_of_a_function_tool_without_metadata() -> None:
    func = JavaFunction(qualname="Tools", method_name="search", parameter_types=[])
    tool = FunctionTool(func=func)
    assert tool.metadata is None

    failed = HookedTool(tool, (), (lambda ctx: ctx,)).call(query="flink")

    assert failed.get_text() == "Tool execute failed."
    assert "requires the JVM resource adapter" in failed.error_message


@pytest.mark.parametrize(
    ("tool_class", "error"),
    [
        (FunctionTool, CancelledError()),
        (FunctionTool, InterruptedError()),
        (FunctionTool, UncapturableException()),
        (Tool, ValueError("custom tool failed")),
        (Tool, NotImplementedError("unsupported call")),
    ],
)
def test_propagated_exceptions_skip_post_hooks(tool_class, error: Exception) -> None:
    delegate = MagicMock(spec=tool_class, metadata=None, resource_context=None)
    delegate.call.side_effect = error
    post = MagicMock()
    with pytest.raises(type(error)) as caught:
        HookedTool(delegate, (), (post,)).call()
    assert caught.value is error
    post.assert_not_called()


def test_post_failure_preserves_cause() -> None:
    agent = HookAgent().add_resource(
        "bad", ResourceType.HOOK, Hook.from_callable(invalid_post)
    )
    agent.add_hooks(
        HookTarget.tools(["query_order"]),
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
    assert ctx.sent_events[-1].responses[0].get_text() == "tenant-1:ABC:tag"
    monkeypatch.setattr(
        type(tool),
        "call",
        lambda *args, **kwargs: pytest.fail("replay re-entered tool wrapper"),
    )
    asyncio.run(process_tool_request(event, ctx))
    replayed = ctx.sent_events[-1].responses[0]
    assert replayed.get_text() == "tenant-1:ABC:tag"
    assert (replayed.call_id, replayed.tool_name) == ("call", "query_order")


def test_yaml_declares_hooks(tmp_path) -> None:
    path = tmp_path / "agent.yaml"
    path.write_text(f"""agents:
  - name: test
    hooks:
      - {{name: suffix, function: '{__name__}:child_tag'}}
      - {{name: tag, function: '{__name__}:HookAgent.tag'}}
    hook_bindings:
      - target: {{tools_matching: 'sea.*'}}
        hook_point: post_call
        hooks: [tag]
    tools:
      - {{name: search, function: '{__name__}:HookAgent.query_order', post_hooks: [suffix]}}
""")
    agents, _, _ = build_agents(path)
    assert (
        cache_for(agents["test"])
        .get_resource("search", ResourceType.TOOL)
        .call(order_id="1", tenant_id="t")
        .get_text()
        == "t:1:child:tag"
    )


def test_discovered_tool_is_wrapped_after_registration() -> None:
    agent = HookAgent().add_hooks(
        HookTarget.tools(["remote"]), hook_point=ToolHookPoint.POST_CALL, hooks=["tag"]
    )
    cache = cache_for(agent)
    with pytest.raises(ValueError, match="remote"):
        cache.validate_tool_hooks()
    raw = cache.get_resource("query_order", ResourceType.TOOL).delegate
    cache.put("remote", ResourceType.TOOL, raw)
    cache.validate_tool_hooks()
    tool = cache.get_resource("remote", ResourceType.TOOL)
    assert tool.call(order_id="a", tenant_id="t").get_text() == "t:a:tag"


def test_async_tool_preserves_future_and_short_circuit() -> None:
    delegate_futures = []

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
            delegate_futures.append(future)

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
        agent.add_hooks(HookTarget.tools(["async"]), hook_point=point, hooks=[name])
    agent.add_hooks(
        HookTarget.tools(["pre_only"]),
        hook_point=ToolHookPoint.PRE_CALL,
        hooks=["check"],
    )
    cache = cache_for(agent)
    cache.put("async", ResourceType.TOOL, AsyncEcho())
    cache.put("pre_only", ResourceType.TOOL, AsyncEcho())
    wrapped = cache.get_resource("async", ResourceType.TOOL)

    async def check_pre_only() -> None:
        pre_only = cache.get_resource("pre_only", ResourceType.TOOL)
        future = await pre_only.call_async(
            MagicMock(), ToolCallContext(), order_id="one"
        )
        assert future is delegate_futures[0]
        assert await future == "ONE"
        cached = await pre_only.call_async(
            MagicMock(), ToolCallContext(), order_id="cached"
        )
        assert (await cached).get_text() == "cached"

        def invalidate(ctx: ToolHookContext) -> ToolHookContext:
            ctx.request.kwargs["order_id"] = float("nan")
            return ctx

        invalid = type(wrapped)(wrapped.delegate, (invalidate,), ())
        with pytest.raises(ValueError, match="Tool None.*JSON arguments"):
            await invalid.call_async(MagicMock(), ToolCallContext(), order_id="one")
        assert len(delegate_futures) == 1

    asyncio.run(check_pre_only())

    async def run(value, **extra: Any) -> tuple:
        future = await wrapped.call_async(
            MagicMock(), ToolCallContext(), order_id=value, **extra
        )
        return (await future).get_text(), (await future).get_text()

    assert asyncio.run(run("one")) == ("ONE:tag", "ONE:tag")
    assert asyncio.run(run("cached")) == ("cached:tag", "cached:tag")
    with pytest.raises(ValueError, match="Tool None.*JSON arguments"):
        asyncio.run(run("one", invalid=object()))

    def prepare(ctx: ToolHookContext) -> ToolHookContext:
        ctx.request.kwargs["steps"].append("pre")
        return ctx

    def check_snapshot(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.request.kwargs["steps"] == ["pre"]
        return ctx.set_result(ToolResponse.text("checked"))

    async def check_pending() -> None:
        steps = []
        snapshot_tool = type(wrapped)(wrapped.delegate, (prepare,), (check_snapshot,))
        future = await snapshot_tool.call_async(
            MagicMock(), ToolCallContext(), order_id="one", steps=steps
        )
        assert steps == []
        await asyncio.sleep(0)
        assert (await future).get_text() == "checked"
        assert steps == []

    asyncio.run(check_pending())


def test_java_hook_requires_adapter_at_initialization() -> None:
    hook = Hook(
        func=ApiJavaFunction(
            qualname="Hooks", method_name="check", parameter_types=["Context"]
        )
    )
    agent = HookAgent().add_resource("foreign", ResourceType.HOOK, hook)
    agent.add_hooks(
        HookTarget.tools(["query_order"]),
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["foreign"],
    )
    cache = cache_for(agent)
    cache.set_java_resource_adapter(None)
    with pytest.raises(RuntimeError, match="Java tool hook needs a Java runtime"):
        cache.validate_tool_hooks()


@pytest.mark.parametrize("stage", [ToolHookPoint.PRE_CALL, ToolHookPoint.POST_CALL])
@pytest.mark.parametrize(
    ("order_id", "expected"),
    [("normal", "t:NORMAL:tag:child"), ("cached", "cached:tag:child")],
)
def test_java_binding_accepts_normalized_results(stage, order_id, expected) -> None:
    parent = HookAgent()
    parent.add_resource(
        "foreign",
        ResourceType.HOOK,
        Hook(
            func=ApiJavaFunction(
                qualname="Hooks", method_name="check", parameter_types=["Context"]
            )
        ),
    )
    parent.add_hooks(
        HookTarget.tools(["query_order"]), hook_point=stage, hooks=["foreign"]
    )
    cache = cache_for(parent)
    adapter = MagicMock()
    adapter.invokeJavaToolHook.side_effect = lambda *args: args[-1]
    cache.set_java_resource_adapter(adapter)
    child = Agent().add_resource(
        "suffix", ResourceType.HOOK, Hook.from_callable(child_tag)
    )
    child.add_hooks(
        HookTarget.tools(["query_order"]),
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["suffix"],
    )
    tool = cache_for(child, cache).get_resource("query_order", ResourceType.TOOL)
    assert tool.call(order_id=order_id, tenant_id="t").get_text() == expected
    assert adapter.invokeJavaToolHook.call_count == (
        stage == ToolHookPoint.POST_CALL or order_id == "normal"
    )


@pytest.mark.parametrize("stage", ["pre", "post"])
@pytest.mark.parametrize("invalid", [None, "raw", {"value": "raw"}])
def test_hook_result_must_be_tool_response(stage, invalid) -> None:
    delegate = MagicMock(spec=Tool, metadata=None, resource_context=None)
    delegate.call.return_value = "executed"
    stop = MagicMock()

    def invalid_result(ctx: ToolHookContext) -> ToolHookContext:
        return ctx.set_result(invalid)

    hooks = (invalid_result, stop)
    wrapped = HookedTool(
        delegate,
        hooks if stage == "pre" else (),
        hooks if stage == "post" else (),
    )
    with pytest.raises(HookExecutionError) as caught:
        wrapped.call()
    assert isinstance(caught.value.__cause__, TypeError)
    assert "Hook result must be a ToolResponse" in str(caught.value.__cause__)
    assert delegate.call.call_count == (stage == "post")
    stop.assert_not_called()


@pytest.mark.parametrize(
    ("value", "expected"),
    [("raw", "raw"), ({"count": 1}, '{"count": 1}'), (None, "null")],
)
def test_post_hooks_receive_normalized_results(value, expected) -> None:
    delegate = MagicMock(spec=Tool, metadata=None, resource_context=None)
    delegate.call.return_value = value

    def inspect(ctx: ToolHookContext) -> ToolHookContext:
        assert isinstance(ctx.result, ToolResponse)
        assert ctx.result.get_text() == expected
        return ctx

    response = HookedTool(delegate, (), (inspect,)).call()
    assert response.get_text() == expected


def test_tool_response_preserves_content_metadata_and_error() -> None:
    response = ToolResponse.error("failed")
    response.metadata["details"] = {"retry": False}
    delegate = MagicMock(spec=Tool, metadata=None, resource_context=None)
    delegate.call.return_value = response

    def inspect(ctx: ToolHookContext) -> ToolHookContext:
        assert ctx.result is response
        return ctx

    assert HookedTool(delegate, (), (inspect,)).call() is response
