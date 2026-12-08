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
from pathlib import Path

import pytest

from flink_agents.api.agents.agent import Agent
from flink_agents.api.decorators import hook
from flink_agents.api.hooks import Hook, HookContext
from flink_agents.api.resource import ResourceType
from flink_agents.api.yaml.loader import build_agents
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.subagent import decode_plan


class SearchAgent(Agent):
    @hook
    @staticmethod
    def check(ctx: HookContext) -> HookContext:
        return ctx


def audit(ctx: HookContext) -> HookContext:
    return ctx


def restore(agent: Agent) -> AgentPlan:
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    return AgentPlan.model_validate_json(plan.model_dump_json(serialize_as_any=True))


class StaticMethodOutsideHook(Agent):
    @staticmethod
    @hook
    def check(ctx: HookContext) -> HookContext:
        return ctx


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
    assert provider.provide(None, plan.config).func.as_callable() is agent_type.check


@pytest.mark.parametrize("agent_type", [ClassMethodInsideHook, ClassMethodOutsideHook])
def test_class_method_hook_fails_in_either_order(agent_type: type[Agent]) -> None:
    with pytest.raises(ValueError, match="Hook check must be a static method"):
        AgentPlan.from_agent(agent_type(), AgentConfiguration())


class Nested:
    class Hooks:
        """Hook functions nested in an importable class."""

        @staticmethod
        def check(ctx: HookContext) -> HookContext:
            return ctx

        def bound(self, ctx: HookContext) -> HookContext:
            return ctx


def test_hook_reference_must_resolve_to_the_original_callable() -> None:
    registered = Hook.from_callable(Nested.Hooks.check)
    assert (
        Hook.model_validate_json(registered.model_dump_json()).func.as_callable()
        is Nested.Hooks.check
    )
    with pytest.raises(ValueError, match="static method"):
        Hook.from_callable(Nested.Hooks().bound)


class SpecializedContext(HookContext):
    pass


class HookSignatures:
    @staticmethod
    def specialized(ctx: "SpecializedContext") -> "SpecializedContext":
        return ctx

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
    with pytest.raises(ValueError, match=error):
        Hook.from_callable(func)


def test_specialized_hook_signature() -> None:
    assert (
        Hook.from_callable(HookSignatures.specialized).func.as_callable()
        is HookSignatures.specialized
    )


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
        ResourceType.TOOL, "search", hook_point="custom", hooks=["check"]
    )
    root = SearchAgent().add_resource("child", ResourceType.AGENT, child)
    root.add_hooks(ResourceType.TOOL, "search", hook_point="custom", hooks=["check"])
    root.add_resource("audit", ResourceType.HOOK, Hook.from_callable(SearchAgent.check))
    root.add_hooks(ResourceType.TOOL, "search", hook_point="custom", hooks=["audit"])
    plan = restore(root)
    assert [b.hooks for b in plan.hook_bindings] == [("check",), ("audit",)]
    child_plan = decode_plan(
        plan.resource_providers[ResourceType.AGENT]["child"].descriptor
    )
    assert [b.hooks for b in child_plan.hook_bindings] == [("check",)]
    resource = plan.resource_providers[ResourceType.HOOK]["audit"].provide(
        None, plan.config
    )
    assert resource.func.as_callable() is SearchAgent.check


def test_repeated_add_appends_without_mutating_agent() -> None:
    agent = Agent()
    for name in ("second", "third", "fourth"):
        agent.add_resource(name, ResourceType.HOOK, Hook.from_callable(audit))
    agent.add_hooks(
        ResourceType.CHAT_MODEL,
        "main",
        hook_point="custom",
        hooks=["second", "third"],
    )
    agent.add_hooks(
        ResourceType.CHAT_MODEL, "main", hook_point="custom", hooks=["fourth"]
    )
    for _ in range(2):
        bindings = restore(agent).hook_bindings
        assert [hook for binding in bindings for hook in binding.hooks] == [
            "second",
            "third",
            "fourth",
        ]


def test_unknown_hook_fails_plan_compilation() -> None:
    agent = SearchAgent().add_hooks(
        ResourceType.TOOL, "remote", hook_point="custom", hooks=["typo"]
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
    assert provider.provide(None, plan.config).func.as_callable() is audit
