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
from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_models.escalation import Escalation, QualitySignals
from flink_agentic_streams.api.chat_models.routing import (
    ModelRouter,
    RouterDeclaration,
    Strategies,
)
from flink_agentic_streams.api.resource import ResourceContext, ResourceType
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.routing.model_router import (
    ModelRouter as RouterResource,
)


class LongEnough:
    pass


def test_declaration_writes_the_java_descriptor_arguments():
    escalation = (
        Escalation.tiers("small", "big")
        .when(QualitySignals.decision("judge", 0.7, "Is it complete?"))
        .when(QualitySignals.custom(LongEnough, {"min": 3}))
        .max_escalations(1)
    )
    args = {}
    escalation.to_arguments(args)
    assert args["escalation_tiers"] == ["small", "big"]
    assert args["escalation_signals"] == [
        {
            "type": "decision_model",
            "decision_model": "judge",
            "min_probability": 0.7,
            "instructions": "Is it complete?",
        },
        {
            "type": "custom",
            "signal_class": f"{__name__}.LongEnough",
            "args": {"min": 3},
        },
    ]
    assert args["escalation_max"] == 1
    assert Escalation.from_arguments("router", args) == escalation


def test_plan_accepts_built_tiers():
    router = (
        ModelRouter.of("small", "big")
        .escalation(Escalation.tiers("small", "big"))
        .build()
    )
    agent = Agent().add_resource("orders_router", ResourceType.MODEL_ROUTER, router)
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    provider = plan.resource_providers[ResourceType.MODEL_ROUTER]["orders_router"]
    resource = provider.provide(Mock(spec=ResourceContext), AgentConfiguration())
    assert resource.escalation == Escalation.tiers("small", "big")
    assert resource.strategy is None
    # Tiers without a declared default start on the first tier.
    assert resource.default_model == "small"


def test_plan_rejects_a_tier_that_is_not_a_candidate():
    router = ModelRouter.of("small", "big").strategy(Strategies.rules({})).build()
    router.arguments["escalation_tiers"] = ["small", "huge"]
    agent = Agent().add_resource("orders_router", ResourceType.MODEL_ROUTER, router)
    with pytest.raises(
        ValueError, match="^Model router 'orders_router' escalation tier 'huge'"
    ):
        AgentPlan.from_agent(agent, AgentConfiguration())


def test_builder_escalation_takes_an_escalation():
    with pytest.raises(TypeError, match="takes an Escalation"):
        ModelRouter.of("small", "big").escalation(["small", "big"])


def test_fluent_cap_must_fit_a_java_int():
    assert Escalation.tiers("a", "b").max_escalations(2**31 - 1).max == 2**31 - 1
    with pytest.raises(ValueError, match="Java int"):
        Escalation.tiers("a", "b").max_escalations(2**31)


def test_tiers_only_declaration_has_no_strategy():
    declaration = RouterDeclaration(
        candidates=["small", "big"], escalation_tiers=["small", "big"]
    )
    assert declaration.strategy is None
    assert declaration.escalation == Escalation.tiers("small", "big")


def test_router_without_strategy_or_tiers_is_rejected():
    with pytest.raises(ValueError, match="strategy or escalation tiers"):
        ModelRouter.of("small", "big").build()


@pytest.mark.parametrize(
    ("build", "message"),
    [
        (lambda: Escalation.tiers("only"), "at least two tiers"),
        (lambda: Escalation.tiers("a", "a"), "more than once"),
        (lambda: Escalation.tiers("a", " "), "non-blank"),
        (lambda: Escalation.tiers("a", "b").max_escalations(0), "at least 1"),
        (lambda: QualitySignals.decision("", 0.5), "non-empty 'decision_model'"),
        (lambda: QualitySignals.decision("judge", 1.5), r"in \[0, 1\]"),
        (lambda: QualitySignals.decision("judge", float("nan")), r"in \[0, 1\]"),
        (lambda: QualitySignals.decision("judge", 0.5, " "), "non-empty string"),
        (lambda: QualitySignals.custom(""), "non-empty 'signal_class'"),
    ],
)
def test_invalid_declarations_fail_where_declared(build, message):
    with pytest.raises(ValueError, match=message):
        build()


def test_tier_must_be_a_candidate():
    with pytest.raises(ValueError, match="tier 'huge' is not one of the candidates"):
        RouterDeclaration(
            candidates=["small", "big"], escalation_tiers=["small", "huge"]
        )


@pytest.mark.parametrize(
    ("arguments", "message"),
    [
        ({"escalation_signals": []}, "without 'escalation_tiers'"),
        ({"escalation_max": 2}, "without 'escalation_tiers'"),
        ({"escalation_tiers": "a,b"}, "expected a list of names"),
        ({"escalation_tiers": ["a", 1]}, "non-string escalation tier"),
        ({"escalation_tiers": ["a", "b"], "escalation_signals": [1]}, "not a map"),
        (
            {"escalation_tiers": ["a", "b"], "escalation_signals": [{"x": 1}]},
            "without a 'type'",
        ),
        (
            {"escalation_tiers": ["a", "b"], "escalation_signals": [{"type": "x"}]},
            "unknown type 'x'",
        ),
        ({"escalation_tiers": ["a", "b"], "escalation_max": 0}, "positive integer"),
        ({"escalation_tiers": ["a", "b"], "escalation_max": True}, "positive integer"),
        ({"escalation_tiers": ["a", "b"], "escalation_max": 0.5}, "positive integer"),
    ],
)
def test_raw_descriptor_arguments_are_checked(arguments, message):
    with pytest.raises(ValueError, match=message):
        Escalation.from_arguments("Model router", arguments).validate("Model router")


def rules_router(**extra: object) -> dict[str, object]:
    return {
        "candidates": ["small", "big"],
        "strategy_type": "rule_based",
        "strategy_args": {"rules": {"big": "code"}},
        **extra,
    }


def test_router_resource_decodes_merged_escalation_arguments():
    # The provider merges ModelRouter.* configuration into these arguments, so the
    # resource decodes the policy from the effective arguments.
    resource = RouterResource(**rules_router(escalation_tiers=["small", "big"]))
    assert resource.escalation == Escalation.tiers("small", "big")
    with pytest.raises(ValueError, match="not one of the candidates"):
        RouterResource(**rules_router(escalation_tiers=["small", "huge"]))


def test_router_resource_without_escalation_still_builds():
    assert RouterResource(**rules_router()).strategy is not None


def test_router_models_round_trip_through_json():
    declaration = RouterDeclaration(**rules_router())
    assert RouterDeclaration.model_validate_json(declaration.model_dump_json())
    resource = RouterResource(**rules_router())
    assert RouterResource.model_validate_json(resource.model_dump_json())


def test_uncapped_sentinel_is_omitted_like_java():
    escalation = Escalation.tiers("a", "b").max_escalations(2**31 - 1)
    arguments = {}
    escalation.to_arguments(arguments)
    assert "escalation_max" not in arguments
    decoded = Escalation.from_arguments(
        "router", {"escalation_tiers": ["a", "b"], "escalation_max": 2**31}
    )
    assert decoded.max is None


def test_decoding_leaves_the_declaration_rules_to_validate():
    decoded = Escalation.from_arguments("router", {"escalation_tiers": ["only"]})
    assert decoded.tier_names == ("only",)
    with pytest.raises(ValueError, match="router escalation needs at least two"):
        decoded.validate("router")


@pytest.mark.parametrize(("raw", "cap"), [(2.0, 2), (1.5, 1)])
def test_numeric_cap_truncates_like_java(raw, cap):
    decoded = Escalation.from_arguments(
        "router", {"escalation_tiers": ["a", "b"], "escalation_max": raw}
    )
    assert decoded.max == cap


def test_fluent_cap_must_be_an_integer():
    for cap in (True, 1.5):
        with pytest.raises(TypeError, match="integer"):
            Escalation.tiers("a", "b").max_escalations(cap)


def test_configured_tiers_apply_when_the_router_is_provided():
    router = ModelRouter.of("small", "big").strategy(Strategies.rules({})).build()
    agent = Agent().add_resource("router", ResourceType.MODEL_ROUTER, router)
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    restored = AgentPlan.model_validate_json(plan.model_dump_json())
    provider = restored.resource_providers[ResourceType.MODEL_ROUTER]["router"]
    config = AgentConfiguration({"ModelRouter.escalation_tiers": ["small", "big"]})
    resource = provider.provide(Mock(spec=ResourceContext), config)
    assert resource.escalation == Escalation.tiers("small", "big")


def test_malformed_tiers_get_the_decoder_diagnostic():
    with pytest.raises(ValueError, match="expected a list of names"):
        RouterResource(**rules_router(escalation_tiers="small,big"))
