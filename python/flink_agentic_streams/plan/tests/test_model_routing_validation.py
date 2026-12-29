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
import json
from pathlib import Path
from typing import Any
from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_models.escalation import Escalation
from flink_agentic_streams.api.chat_models.routing import ModelRouter, Strategies
from flink_agentic_streams.api.resource import (
    JavaResourceDescriptor,
    ResourceContext,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource_provider import (
    JavaResourceProvider,
    PythonResourceProvider,
)
from flink_agentic_streams.plan.routing.model_router import (
    ModelRouter as RouterResource,
)
from flink_agentic_streams.plan.routing.validation import validate_routing
from flink_agentic_streams.plan.tests.actions.test_model_routing import NoArgs, Select


def descriptor(**changes: Any):
    args = {
        "candidates": ["small", "big"],
        "strategy_type": "rule_based",
        "strategy_args": {"rules": {"big": "code"}},
    }
    args.update(changes)
    return ResourceDescriptor(
        clazz="flink_agentic_streams.api.chat_models.routing.ModelRouter", **args
    )


def compile_router(router):
    agent = Agent().add_resource("router", ResourceType.MODEL_ROUTER, router)
    return AgentPlan.from_agent(agent, AgentConfiguration())


@pytest.mark.parametrize("executor", [Select, NoArgs])
def test_custom_plan_round_trip(executor):
    router = ModelRouter.of("small").strategy(Strategies.custom(executor)).build()
    plan = compile_router(router)
    restored = AgentPlan.model_validate_json(plan.model_dump_json())
    validate_routing(restored.resource_providers)
    provider = restored.resource_providers[ResourceType.MODEL_ROUTER]["router"]
    assert isinstance(provider, PythonResourceProvider)
    assert provider.descriptor.arguments == router.arguments


@pytest.mark.parametrize(
    "changes",
    [
        {"candidates": []},
        {"candidates": ["small", "small"]},
        {"default_model": "absent"},
        {"strategy_type": "unknown"},
        {
            "strategy_type": "decision_model",
            "strategy_args": {"decision_model": "decider"},
        },
        {"strategy_args": {"rules": {"absent": "x"}}},
        {"strategy_args": {"rules": {"small": "["}}},
        {"strategy_args": {"rules": {"small": r"\p{Alpha}"}}},
        {"strategy_type": "custom", "strategy_executor_class": "builtins.str"},
        {
            "strategy_type": "custom",
            "strategy_executor_class": "missing.module.Executor",
        },
    ],
)
def test_invalid_raw_descriptor_fails_during_plan_compilation(changes):
    with pytest.raises((ValueError, ImportError, AttributeError)):
        compile_router(descriptor(**changes))


def test_java_router_rejected_only_when_compiling_python_agent():
    with pytest.raises(TypeError, match="Python descriptor"):
        compile_router(
            JavaResourceDescriptor(
                clazz="org.apache.flink.agenticstreams.plan.routing.ModelRouter",
                candidates=["small"],
                strategy_type="rule_based",
            )
        )


def test_plan_detects_collision_across_registration_sources():
    agent = Agent()
    agent.resources[ResourceType.MODEL_ROUTER]["same"] = descriptor()
    agent.resources[ResourceType.CHAT_MODEL]["same"] = ResourceDescriptor(
        clazz="some.module.Setup"
    )
    with pytest.raises(ValueError, match="both a chat model and a model router"):
        AgentPlan.from_agent(agent, AgentConfiguration())


def test_python_rules_router_matches_snapshot():
    snapshot = (
        Path(__file__).resolve().parents[4]
        / "e2e-test/cross-language-agent-plan-snapshots/python/agent_plan_with_rules_router.json"
    )
    plan = compile_router(descriptor())
    assert json.loads(plan.model_dump_json()) == json.loads(snapshot.read_text())


def test_plan_provides_declarations_as_the_plan_resource():
    plan = compile_router(
        ModelRouter.of("small").strategy(Strategies.rules({})).build()
    )
    provider = plan.resource_providers[ResourceType.MODEL_ROUTER]["router"]
    assert isinstance(provider.provide(None, AgentConfiguration()), RouterResource)


@pytest.mark.parametrize(
    ("module", "clazz"),
    [
        ("", ResourceName.ModelRouter.MODEL_ROUTER),
        ("flink_agentic_streams.api.chat_models.routing", "ModelRouter"),
        ("my.routers", "CustomRouter"),
    ],
)
def test_restored_python_router_is_always_provided_as_the_resource(module, clazz):
    plan = json.loads(compile_router(descriptor()).model_dump_json())
    router = plan["resource_providers"]["model_router"]["router"]["descriptor"]
    router["target_module"], router["target_clazz"] = module, clazz
    restored = AgentPlan.model_validate(plan)
    provider = restored.resource_providers[ResourceType.MODEL_ROUTER]["router"]
    assert isinstance(provider.provide(None, AgentConfiguration()), RouterResource)
    assert provider.descriptor.arguments == descriptor().arguments


def test_custom_router_class_is_provided_as_the_resource():
    plan = compile_router(
        ResourceDescriptor(clazz="my.routers.CustomRouter", **descriptor().arguments)
    )
    provider = plan.resource_providers[ResourceType.MODEL_ROUTER]["router"]
    assert isinstance(provider.provide(None, AgentConfiguration()), RouterResource)


def test_restored_plan_with_an_invalid_router_fails():
    plan = json.loads(compile_router(descriptor()).model_dump_json())
    router = plan["resource_providers"]["model_router"]["router"]["descriptor"]
    router["arguments"]["default_model"] = "absent"
    with pytest.raises(ValueError, match="default model"):
        AgentPlan.model_validate(plan)


def test_configured_default_model_must_be_a_candidate():
    plan = compile_router(
        ModelRouter.of("small").strategy(Strategies.rules({})).build()
    )
    provider = plan.resource_providers[ResourceType.MODEL_ROUTER]["router"]
    config = AgentConfiguration({"ModelRouter.default_model": "outside"})
    with pytest.raises(ValueError, match="default model must be a candidate"):
        provider.provide(Mock(spec=ResourceContext), config)


def test_declaration_is_not_a_resource():
    with pytest.raises(TypeError, match=r"ModelRouter\.of"):
        ModelRouter()


def test_restored_plan_keeps_a_java_router():
    provider = JavaResourceProvider(
        name="router",
        type=ResourceType.MODEL_ROUTER,
        descriptor=JavaResourceDescriptor(
            clazz=ResourceName.ModelRouter.Java.MODEL_ROUTER,
            candidates=["small"],
            strategy_type="rule_based",
        ),
    )
    plan = AgentPlan(
        actions={}, resource_providers={ResourceType.MODEL_ROUTER: {"router": provider}}
    )
    restored = AgentPlan.model_validate_json(plan.model_dump_json())
    assert isinstance(
        restored.resource_providers[ResourceType.MODEL_ROUTER]["router"],
        JavaResourceProvider,
    )


def test_plan_accepts_escalation_on_a_strategy_router():
    router = ModelRouter.of("small", "big").strategy(Strategies.rules({})).build()
    Escalation.tiers("small", "big").to_arguments(router.arguments)
    compile_router(router)


def test_plan_error_names_the_router_once():
    router = ModelRouter.of("small", "big").strategy(Strategies.rules({})).build()
    router.arguments["escalation_tiers"] = ["small"]
    agent = Agent().add_resource("orders_router", ResourceType.MODEL_ROUTER, router)
    with pytest.raises(
        ValueError,
        match=r"^Model router 'orders_router' escalation needs at least two tiers",
    ):
        AgentPlan.from_agent(agent, AgentConfiguration())
