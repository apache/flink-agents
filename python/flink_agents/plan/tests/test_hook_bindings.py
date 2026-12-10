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
"""Hook declarations survive transport independently of resource discovery."""

from collections.abc import AsyncIterator, Iterator
from copy import copy
from pathlib import Path

import pytest

from flink_agents.api.agents.agent import Agent
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.decorators import hook, tool
from flink_agents.api.hooks import (
    ChatCallArguments,
    ChatCallRequest,
    Hook,
    HookBinding,
    HookContext,
    HookExecutionError,
    HookTarget,
    ToolCallRequest,
    ToolHookPoint,
)
from flink_agents.api.resource import ResourceType
from flink_agents.api.tools.tool_response import ToolResponse
from flink_agents.api.yaml.loader import build_agents
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.function import PythonFunction
from flink_agents.plan.hook import Hook as PlanHook
from flink_agents.plan.hooks import _ChatHookContext, _ToolHookContext
from flink_agents.plan.subagent import decode_plan


class SearchAgent(Agent):
    @hook
    @staticmethod
    def check(ctx: HookContext) -> HookContext:
        return ctx


def audit(ctx: HookContext) -> HookContext:
    return ctx


def missing_context(ctx: HookContext) -> HookContext:
    return None


def copy_context(ctx: HookContext) -> HookContext:
    return copy(ctx)


@pytest.mark.parametrize(
    "context",
    [
        _ToolHookContext(ToolCallRequest("search", (), {})).set_result(
            ToolResponse.text("ok")
        ),
        _ChatHookContext(
            ChatCallRequest("model", ChatCallArguments(messages=[])),
            ChatResult(message=ChatMessage.assistant("ok")),
        ),
    ],
)
@pytest.mark.parametrize("func", [missing_context, copy_context])
def test_hook_rejects_invalid_post_results(context, func) -> None:
    hook = PlanHook(function=PythonFunction.from_callable(func))
    call = hook.call_chat if isinstance(context, _ChatHookContext) else hook.call
    with pytest.raises(HookExecutionError):
        call(context)


def restore(agent: Agent) -> AgentPlan:
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    return AgentPlan.model_validate_json(plan.model_dump_json(serialize_as_any=True))


class StaticMethodOutsideHook(Agent):
    @staticmethod
    @hook
    def check(ctx: HookContext) -> HookContext:
        return ctx

    @staticmethod
    @tool(pre_hooks=["check"])
    def search(query: str) -> str:
        return query


def test_staticmethod_preserves_inner_tool_hook_binding() -> None:
    plan = restore(StaticMethodOutsideHook())
    (binding,) = plan.hook_bindings
    assert binding.target == HookTarget.tools(["search"])
    assert binding.hook_point == ToolHookPoint.PRE_CALL
    assert binding.hooks == ("check",)


class ClassMethodOutsideHook(Agent):
    @classmethod
    @hook
    def check(cls, ctx: HookContext) -> HookContext:
        return ctx


class ClassMethodInsideHook(Agent):
    @hook
    @classmethod
    def check(cls, ctx: HookContext) -> HookContext:
        return ctx


@pytest.mark.parametrize("agent_type", [SearchAgent, StaticMethodOutsideHook])
def test_static_hook_registers_in_either_order(agent_type: type[Agent]) -> None:
    plan = restore(agent_type())
    provider = plan.resource_providers[ResourceType.HOOK]["check"]
    executable = provider.provide(None, plan.config)
    ctx = _ToolHookContext(ToolCallRequest("search", (), {}))
    assert executable.call(ctx) is ctx


@pytest.mark.parametrize("agent_type", [ClassMethodInsideHook, ClassMethodOutsideHook])
def test_class_method_hook_fails_in_either_order(agent_type: type[Agent]) -> None:
    with pytest.raises(TypeError, match="check.*@staticmethod"):
        AgentPlan.from_agent(agent_type(), AgentConfiguration())


class SpecializedContext(HookContext):
    pass


class Nested:
    class Hooks:
        """Nested hook declarations."""

        @staticmethod
        def check(ctx: "SpecializedContext") -> "SpecializedContext":
            return ctx


def test_nested_specialized_hook_survives_plan_transport() -> None:
    hook = Hook.from_callable(Nested.Hooks.check)
    plan = restore(Agent().add_resource("check", ResourceType.HOOK, hook))
    resource = plan.resource_providers[ResourceType.HOOK]["check"].provide(
        None, plan.config
    )
    assert resource.function.as_callable() is Nested.Hooks.check


class HookSignatures:
    def instance_method(self: HookContext) -> HookContext:
        return self

    @classmethod
    def class_method(cls, ctx: HookContext) -> HookContext:
        return ctx

    @staticmethod
    async def coroutine(ctx: HookContext) -> HookContext:
        return ctx

    @staticmethod
    def generator(ctx: HookContext) -> Iterator[HookContext]:
        yield ctx

    @staticmethod
    async def async_generator(ctx: HookContext) -> AsyncIterator[HookContext]:
        yield ctx

    @staticmethod
    def missing_parameter_type(ctx) -> HookContext:
        return ctx

    @staticmethod
    def missing_return_type(ctx: HookContext):  # noqa: ANN205
        return ctx

    @staticmethod
    def unrelated_type(ctx: str) -> str:
        return ctx

    @staticmethod
    def different_types(ctx: SpecializedContext) -> HookContext:
        return ctx


@pytest.mark.parametrize(
    ("func", "error"),
    [
        (HookSignatures.instance_method, "static method"),
        (HookSignatures.class_method, "static method"),
        (HookSignatures.coroutine, "synchronously"),
        (HookSignatures.generator, "synchronously"),
        (HookSignatures.async_generator, "synchronously"),
        (HookSignatures.missing_parameter_type, "same HookContext type"),
        (HookSignatures.missing_return_type, "same HookContext type"),
        (HookSignatures.unrelated_type, "same HookContext type"),
        (HookSignatures.different_types, "same HookContext type"),
    ],
)
def test_invalid_hook_signature(func, error: str) -> None:
    agent = Agent().add_resource("check", ResourceType.HOOK, Hook.from_callable(func))
    with pytest.raises(ValueError, match=error):
        AgentPlan.from_agent(agent, AgentConfiguration())


class InvalidHookAgent(Agent):
    @hook
    @staticmethod
    def check(ctx: SpecializedContext) -> HookContext:
        return ctx


def test_decorated_hook_validates_signature_during_plan_construction() -> None:
    with pytest.raises(ValueError, match="same HookContext type"):
        AgentPlan.from_agent(InvalidHookAgent(), AgentConfiguration())


def test_local_registration_order_and_child_scope() -> None:
    child = Agent().add_hooks(
        HookTarget.tools(["search"]), hook_point="custom", hooks=["check"]
    )
    root = SearchAgent().add_resource("child", ResourceType.AGENT, child)
    root.add_hooks(HookTarget.tools(["search"]), hook_point="custom", hooks=["check"])
    root.add_resource("audit", ResourceType.HOOK, Hook.from_callable(SearchAgent.check))
    root.add_hooks(HookTarget.tools(["search"]), hook_point="custom", hooks=["audit"])
    plan = restore(root)
    assert [b.hooks for b in plan.hook_bindings] == [("check",), ("audit",)]
    child_plan = decode_plan(
        plan.resource_providers[ResourceType.AGENT]["child"].descriptor
    )
    assert [b.hooks for b in child_plan.hook_bindings] == [("check",)]
    resource = plan.resource_providers[ResourceType.HOOK]["audit"].provide(
        None, plan.config
    )
    assert resource.function.as_callable() is SearchAgent.check


@pytest.mark.parametrize(
    "target",
    [
        {},
        {"resource_type": "chat_model", "mcp_server": "git"},
        {"resource_type": "tool", "names": []},
        {"resource_type": "tool", "names": [3]},
        {"resource_type": "tool", "pattern": 2},
        {"resource_type": "tool", "mcp_server": True},
        {"resource_type": "tool", "names": ["a"], "pattern": "a.*"},
        {"resource_type": "tool", "names": ["a"], "mcp_server": "git"},
        {"resource_type": "tool", "pattern": " "},
    ],
)
def test_invalid_plan_target(target: dict) -> None:
    with pytest.raises(ValueError):
        HookTarget.model_validate(target)


@pytest.mark.parametrize(("point", "hooks"), [(True, ["audit"]), ("pre_call", [3])])
def test_plan_binding_rejects_non_string_fields(point, hooks) -> None:
    with pytest.raises(ValueError):
        HookBinding.model_validate(
            {"target": {"resource_type": "tool"}, "hook_point": point, "hooks": hooks}
        )


def test_named_tool_target_rejects_none() -> None:
    with pytest.raises(ValueError):
        HookTarget.tools(None)


def test_invalid_target_pattern_fails_at_declaration() -> None:
    with pytest.raises(ValueError, match="Invalid tool name pattern"):
        HookTarget.tools_matching("[")
    with pytest.raises(ValueError, match="Invalid tool name pattern"):
        HookTarget.mcp_tools("git", "[")


def test_preserves_java_pattern_until_matching() -> None:
    data = {"resource_type": "tool", "pattern": "(?<name>search)", "mcp_server": "git"}
    target = HookTarget.model_validate(data)
    assert target.model_dump(mode="json") == data
    assert not target._matches("search", "other")
    with pytest.raises(ValueError, match="Invalid tool name pattern"):
        target._matches("search", "git")


@pytest.mark.parametrize("names", ["audit", "", {"audit"}, set(), False, [3], [" "]])
def test_invalid_hook_sequences_are_rejected(names) -> None:
    with pytest.raises(ValueError, match="Hook"):
        Agent().add_hooks(HookTarget.all_tools(), hook_point="pre_call", hooks=names)
    for field in ("pre_hooks", "post_hooks"):
        with pytest.raises(ValueError, match="Hook"):
            tool(**{field: names})(audit)


def test_empty_hook_list_is_ignored() -> None:
    agent = Agent()
    assert (
        agent.add_hooks(HookTarget.tools(["search"]), hook_point="custom", hooks=[])
        is agent
    )
    assert not agent.hook_bindings


@pytest.mark.parametrize(
    ("target", "hooks"),
    [(" ", []), ("search", None)],
)
def test_add_hooks_rejects_invalid_bindings(target: str, hooks) -> None:
    with pytest.raises(ValueError):
        Agent().add_hooks(HookTarget.tools([target]), hook_point="custom", hooks=hooks)


def test_repeated_add_appends_without_mutating_agent() -> None:
    agent = Agent()
    for name in ("second", "third", "fourth"):
        agent.add_resource(name, ResourceType.HOOK, Hook.from_callable(audit))
    agent.add_hooks(
        HookTarget.tools(["main"]),
        hook_point="custom",
        hooks=("second", "third", "second"),
    )
    agent.add_hooks(HookTarget.tools(["main"]), hook_point="custom", hooks=["fourth"])
    for _ in range(2):
        bindings = restore(agent).hook_bindings
        assert [hook for binding in bindings for hook in binding.hooks] == [
            "second",
            "third",
            "second",
            "fourth",
        ]


def test_unknown_hook_fails_plan_compilation() -> None:
    agent = SearchAgent().add_hooks(
        HookTarget.tools(["remote"]), hook_point="custom", hooks=["typo"]
    )
    with pytest.raises(ValueError, match="Unknown hook 'typo'"):
        restore(agent)


def test_yaml_hook_resource_survives_transport(tmp_path: Path) -> None:
    path = tmp_path / "agent.yaml"
    path.write_text(
        "agents:\n  - name: test\n"
        f"    hooks: [{{name: audit, function: '{__name__}:audit'}}]\n"
    )
    agents, _, _ = build_agents(path)
    plan = restore(agents["test"])
    provider = plan.resource_providers[ResourceType.HOOK]["audit"]
    assert provider.provide(None, plan.config).function.as_callable() is audit
