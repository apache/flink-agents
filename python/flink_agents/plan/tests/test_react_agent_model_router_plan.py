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
################################################################################
"""Plan compilation tests for ReActAgent with ModelRouter."""

from flink_agents.api.agents.agent import Agent
from flink_agents.api.agents.react_agent import (
    ROUTER_SKILL_BINDINGS_CONFIG_KEY,
    ReActAgent,
)
from flink_agents.api.chat_models.routing import ModelRouter, Strategies
from flink_agents.api.resource import ResourceDescriptor, ResourceType
from flink_agents.api.skills import BASH_TOOL, LOAD_SKILL_TOOL, Skills, SkillSourceSpec
from flink_agents.api.subagent import InternalSubagentResourceDescriptorBuilder
from flink_agents.plan.agent_plan import SKILLS_CONFIG, AgentPlan
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.subagent import decode_plan

_CHAT_MODEL_CLASS = (
    "flink_agents.integrations.chat_models.ollama_chat_model.OllamaChatModelSetup"
)


def _chat_model(**kwargs: object) -> ResourceDescriptor:
    return ResourceDescriptor(clazz=_CHAT_MODEL_CLASS, **kwargs)


def _rules_router(*candidates: str) -> ResourceDescriptor:
    return (
        ModelRouter.of(*candidates)
        .strategy(Strategies.rules({}))
        .default_model(candidates[0])
        .build()
    )


def _child_desc(child: Agent) -> ResourceDescriptor:
    return InternalSubagentResourceDescriptorBuilder().agent(child).build()


def _decoded_child(parent_plan: AgentPlan, name: str) -> AgentPlan:
    provider = parent_plan.resource_providers[ResourceType.AGENT][name]
    return decode_plan(provider.descriptor)


def _skills_config_of(plan: AgentPlan) -> Skills | None:
    skills_map = plan.resource_providers.get(ResourceType.SKILLS)
    if not skills_map or SKILLS_CONFIG not in skills_map:
        return None
    provider = skills_map[SKILLS_CONFIG]
    return Skills.model_validate(provider.serialized)


def test_plan_augments_candidates_strips_bindings_and_registers_bash() -> None:
    """Router candidates are augmented in place without mutating originals."""
    small = _chat_model(skills=["existing"])
    big = _chat_model(tools=[BASH_TOOL])
    untouched = _chat_model(model="other")

    agent = ReActAgent(
        model_router=_rules_router("small", "big"),
        skills=["agent-skill"],
    )
    agent.add_resource("small", ResourceType.CHAT_MODEL, small)
    agent.add_resource("big", ResourceType.CHAT_MODEL, big)
    agent.add_resource("untouched", ResourceType.CHAT_MODEL, untouched)

    plan = AgentPlan.from_agent(agent, AgentConfiguration())

    # Compile-time bindings stripped from compiled Action.config; raw agent intact.
    assert plan.actions["start_action"].config["use_model_router"] is True
    assert ROUTER_SKILL_BINDINGS_CONFIG_KEY not in plan.actions["start_action"].config
    assert ROUTER_SKILL_BINDINGS_CONFIG_KEY in agent.actions["start_action"][2]

    small_desc = plan.resource_providers[ResourceType.CHAT_MODEL]["small"].descriptor
    big_desc = plan.resource_providers[ResourceType.CHAT_MODEL]["big"].descriptor
    other_desc = plan.resource_providers[ResourceType.CHAT_MODEL][
        "untouched"
    ].descriptor

    assert small_desc.arguments["skills"] == ["existing", "agent-skill"]
    assert big_desc.arguments["skills"] == ["agent-skill"]
    assert "skills" not in other_desc.arguments
    # Originals untouched.
    assert small.arguments["skills"] == ["existing"]
    assert "skills" not in big.arguments
    # Built-in bash tool registered.
    assert BASH_TOOL in plan.resource_providers[ResourceType.TOOL]


def test_root_only_subagent_localization_and_no_parent_skill_leak() -> None:
    """Sub-agents localize from unaugmented <root> only, honoring shadowing."""
    root_skills = Skills.from_local_dir("/tmp/py-root-skills")
    child_skills = Skills.from_local_dir("/tmp/py-child-skills")

    child = ReActAgent(
        model_router=_rules_router("shared", "plain", "mid_only", "shadowed"),
        skills=child_skills,
    )
    child.add_resource("shadowed", ResourceType.MODEL_ROUTER, _rules_router("shared"))

    mid = Agent()
    mid.add_resource("mid_only", ResourceType.CHAT_MODEL, _chat_model(model="mid"))
    mid.add_resource("child", ResourceType.AGENT, _child_desc(child))

    root = ReActAgent(
        model_router=_rules_router("shared"),
        skills=["root-only-skill"],
    )
    root.add_resource("root_skills", ResourceType.SKILLS, root_skills)
    root.add_resource(
        "shared",
        ResourceType.CHAT_MODEL,
        _chat_model(skills=["root-declared"], tools=[BASH_TOOL]),
    )
    root.add_resource("plain", ResourceType.CHAT_MODEL, _chat_model(model="plain"))
    root.add_resource("shadowed", ResourceType.CHAT_MODEL, _chat_model(model="shadow"))
    root.add_resource("mid", ResourceType.AGENT, _child_desc(mid))

    root_plan = AgentPlan.from_agent(root, AgentConfiguration())

    assert root_plan.resource_providers[ResourceType.CHAT_MODEL][
        "shared"
    ].descriptor.arguments["skills"] == ["root-declared", "root-only-skill"]

    child_plan = _decoded_child(_decoded_child(root_plan, "mid"), "child")
    child_models = child_plan.resource_providers[ResourceType.CHAT_MODEL]

    assert set(child_models.keys()) == {"shared", "plain"}
    assert child_models["shared"].descriptor.arguments["skills"] == ["root-declared"]
    assert [
        SkillSourceSpec.model_validate(s)
        for s in child_models["shared"].descriptor.arguments["skills_sources"]
    ] == child_skills.sources
    # Case 1(a): skill-bearing <root> candidate -> <root> skills prepended.
    assert _skills_config_of(child_plan).sources == [
        *root_skills.sources,
        *child_skills.sources,
    ]
    assert BASH_TOOL in child_plan.resource_providers[ResourceType.TOOL]
    assert LOAD_SKILL_TOOL in child_plan.resource_providers[ResourceType.TOOL]


def test_subagent_skills_cases_and_binding_aware_memoization() -> None:
    """Verify Case 1 plain, Case 3, and shared sub-agent memoization."""
    root_skills_a = Skills.from_local_dir("/tmp/py-root-a")
    root_skills_b = Skills.from_local_dir("/tmp/py-root-b")
    child_skills = Skills.from_local_dir("/tmp/py-child-plain")

    child_plain = ReActAgent(
        model_router=_rules_router("plain"),
        skills=child_skills,
    )
    shared_case3 = ReActAgent(
        model_router=_rules_router("plain"),
        skills=["extra-skill"],
    )

    root_a = Agent()
    root_a.add_resource("s", ResourceType.SKILLS, root_skills_a)
    root_a.add_resource("plain", ResourceType.CHAT_MODEL, _chat_model(model="model-a"))
    root_a.add_resource("c_plain", ResourceType.AGENT, _child_desc(child_plain))
    root_a.add_resource("c1", ResourceType.AGENT, _child_desc(shared_case3))
    root_a.add_resource("c2", ResourceType.AGENT, _child_desc(shared_case3))

    plan_a = AgentPlan.from_agent(root_a, AgentConfiguration())

    # Case 1 plain: child shadows <root> without merging root_skills_a.
    assert _skills_config_of(_decoded_child(plan_a, "c_plain")).sources == (
        child_skills.sources
    )
    # Case 3: no synthetic _skills_config; both c1 and c2 see model-a.
    c1_plan = _decoded_child(plan_a, "c1")
    c2_plan = _decoded_child(plan_a, "c2")
    assert _skills_config_of(c1_plan) is None
    assert (
        c1_plan.resource_providers[ResourceType.CHAT_MODEL]["plain"].descriptor
        == c2_plan.resource_providers[ResourceType.CHAT_MODEL]["plain"].descriptor
    )
    assert (
        c1_plan.resource_providers[ResourceType.CHAT_MODEL][
            "plain"
        ].descriptor.arguments["model"]
        == "model-a"
    )

    # Re-compiling the same shared_case3 under a different root_b gets model-b.
    root_b = Agent()
    root_b.add_resource("s", ResourceType.SKILLS, root_skills_b)
    root_b.add_resource("plain", ResourceType.CHAT_MODEL, _chat_model(model="model-b"))
    root_b.add_resource("c", ResourceType.AGENT, _child_desc(shared_case3))

    plan_b = AgentPlan.from_agent(root_b, AgentConfiguration())
    c_b_plan = _decoded_child(plan_b, "c")
    assert (
        c_b_plan.resource_providers[ResourceType.CHAT_MODEL][
            "plain"
        ].descriptor.arguments["model"]
        == "model-b"
    )
