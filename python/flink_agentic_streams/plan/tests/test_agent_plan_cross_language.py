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
"""Layer B plan-compile tests for cross-language ``Function`` descriptors (Python side)."""

import json
import os
from pathlib import Path

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.core_options import (
    AgentExecutionOptions,
    ConditionEvaluationFailureStrategy,
)
from flink_agentic_streams.api.decorators import action
from flink_agentic_streams.api.events.event import Event, InputEvent
from flink_agentic_streams.api.function import (
    JavaFunction as ApiJavaFunction,
)
from flink_agentic_streams.api.function import (
    PythonFunction as ApiPythonFunction,
)
from flink_agentic_streams.api.hooks import Hook, HookContext, HookTarget, ToolHookPoint
from flink_agentic_streams.api.resource import JavaResourceDescriptor, ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import (
    JavaFunction as PlanJavaFunction,
)
from flink_agentic_streams.plan.function import (
    PythonFunction as PlanPythonFunction,
)
from flink_agentic_streams.plan.hook import Hook as PlanHook
from flink_agentic_streams.plan.resource_provider import (
    JavaResourceProvider,
)

# python/flink_agentic_streams/plan/tests/test_*.py -> repo root is parents[4].
_REPO_ROOT = Path(__file__).resolve().parents[4]
_SNAPSHOT_DIR = _REPO_ROOT / "e2e-test" / "cross-language-agent-plan-snapshots"


def _regenerate_enabled() -> bool:
    return os.environ.get("REGENERATE_SNAPSHOTS", "").lower() in {"1", "true", "yes"}


def _plan_dump_json(plan: AgentPlan) -> str:
    """Stable JSON form of an AgentPlan, indented for diff-friendliness."""
    return plan.model_dump_json(serialize_as_any=True, indent=2)


def _dummy_action(event: Event, ctx: RunnerContext) -> None:
    """Plain Python callable referenced by Python-target plans."""


def _make_java_function_descriptor() -> ApiJavaFunction:
    return ApiJavaFunction.for_action("com.example.Handlers", "handle")


def _make_python_function_descriptor() -> ApiPythonFunction:
    return ApiPythonFunction(
        module=_dummy_action.__module__,
        qualname=_dummy_action.__qualname__,
    )


# ── api → plan promotion (Python side) ──────────────────────────────────


def test_compile_agent_with_python_function_descriptor() -> None:
    """ApiPythonFunction added via add_action becomes plan PythonFunction."""
    agent = Agent()
    pf = _make_python_function_descriptor()
    agent.add_action(name="act", trigger_conditions=[InputEvent.EVENT_TYPE], func=pf)

    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    action = plan.actions["act"]

    assert isinstance(action.exec, PlanPythonFunction), (
        f"Expected plan PythonFunction, got {type(action.exec).__name__}"
    )
    assert action.exec.module == pf.module
    assert action.exec.qualname == pf.qualname
    assert action.trigger_conditions == [InputEvent.EVENT_TYPE]


def test_compile_agent_with_java_function_descriptor() -> None:
    """ApiJavaFunction added via add_action becomes plan JavaFunction.

    Python's ``_to_plan_function`` does NOT resolve the Java class — it
    keeps ``parameter_types`` as opaque strings. This is the documented
    asymmetry from Java, which calls ``Class.forName`` at this point.
    """
    agent = Agent()
    jf = _make_java_function_descriptor()
    agent.add_action(name="act", trigger_conditions=[InputEvent.EVENT_TYPE], func=jf)

    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    action = plan.actions["act"]

    assert isinstance(action.exec, PlanJavaFunction), (
        f"Expected plan JavaFunction, got {type(action.exec).__name__}"
    )
    assert action.exec.qualname == jf.qualname
    assert action.exec.method_name == jf.method_name
    assert list(action.exec.parameter_types) == list(jf.parameter_types)
    assert action.trigger_conditions == [InputEvent.EVENT_TYPE]


def test_compile_agent_with_descriptor_action_class_attribute() -> None:
    """``action(...)(descriptor)`` as a class attribute becomes a plan action.

    The descriptor-first declaration form mirrors Java's ``@Action`` field: the
    attribute name is the action name and the wrapped descriptor is the
    executable target, with no placeholder body required.
    """

    class DescriptorAgent(Agent):
        handle = action(InputEvent.EVENT_TYPE)(
            ApiJavaFunction.for_action("com.example.Handlers", "handle")
        )

    plan = AgentPlan.from_agent(DescriptorAgent(), AgentConfiguration())
    compiled = plan.actions["handle"]

    assert isinstance(compiled.exec, PlanJavaFunction), (
        f"Expected plan JavaFunction, got {type(compiled.exec).__name__}"
    )
    assert compiled.exec.qualname == "com.example.Handlers"
    assert compiled.exec.method_name == "handle"
    assert compiled.trigger_conditions == [InputEvent.EVENT_TYPE]


def test_compile_agent_with_named_descriptor_action_class_attribute() -> None:
    """``name=`` on the descriptor form overrides the attribute name."""

    class NamedDescriptorAgent(Agent):
        handle = action(InputEvent.EVENT_TYPE, name="renamed")(
            ApiJavaFunction.for_action("com.example.Handlers", "handle")
        )

    plan = AgentPlan.from_agent(NamedDescriptorAgent(), AgentConfiguration())

    assert "renamed" in plan.actions
    assert "handle" not in plan.actions


def test_python_plan_compile_does_not_validate_java_class_exists() -> None:
    """Python plan compile must not require the Java class to exist locally.

    Cross-language descriptors are pure data on the Python side; class
    resolution happens later on the Java side at runtime. A
    nonexistent FQN must compile cleanly here.
    """
    agent = Agent()
    fake = ApiJavaFunction(
        qualname="com.does.not.Exist",
        method_name="ghost",
        parameter_types=["java.lang.String", "int"],
    )
    agent.add_action(name="act", trigger_conditions=[InputEvent.EVENT_TYPE], func=fake)

    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    assert plan.actions["act"].exec.qualname == "com.does.not.Exist"


def test_compile_preserves_action_config() -> None:
    agent = Agent()
    agent.add_action(
        name="act",
        trigger_conditions=[InputEvent.EVENT_TYPE],
        func=_make_python_function_descriptor(),
        timeout_sec=30,
        retry=2,
    )

    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    assert plan.actions["act"].config == {"timeout_sec": 30, "retry": 2}


def test_compile_rejects_unknown_function_descriptor() -> None:
    """Sanity: an unknown ApiFunction subclass should be refused."""
    from flink_agentic_streams.api.function import Function as ApiFunction

    class WeirdFunction(ApiFunction):
        pass

    agent = Agent()
    agent.add_action(
        name="act", trigger_conditions=[InputEvent.EVENT_TYPE], func=WeirdFunction()
    )

    with pytest.raises(TypeError, match="Unsupported function descriptor"):
        AgentPlan.from_agent(agent, AgentConfiguration())


# ── Plan JSON shape (Python side) ───────────────────────────────────────


def _java_action_plan() -> AgentPlan:
    """Minimal plan with a single cross-language Java-target action."""
    agent = Agent()
    agent.add_action(
        name="handle",
        trigger_conditions=[InputEvent.EVENT_TYPE, "attributes.ready == true"],
        func=_make_java_function_descriptor(),
    )
    config = AgentConfiguration()
    config.set(
        AgentExecutionOptions.CONDITION_EVALUATION_FAILURE_STRATEGY,
        ConditionEvaluationFailureStrategy.FAIL,
    )
    return AgentPlan.from_agent(agent, config)


def _python_action_plan() -> AgentPlan:
    """Minimal plan with a single same-language Python-target action."""
    agent = Agent()
    agent.add_action(
        name="handle",
        trigger_conditions=[InputEvent.EVENT_TYPE],
        func=_make_python_function_descriptor(),
    )
    return AgentPlan.from_agent(agent, AgentConfiguration())


def test_python_plan_with_java_action_has_expected_exec_shape() -> None:
    """Pin the wire shape of a Java-target action's ``exec`` block."""
    plan = _java_action_plan()
    parsed = json.loads(_plan_dump_json(plan))
    exec_block = parsed["actions"]["handle"]["exec"]

    assert exec_block == {
        "func_type": "JavaFunction",
        "qualname": "com.example.Handlers",
        "method_name": "handle",
        "parameter_types": [
            "org.apache.flink.agenticstreams.api.Event",
            "org.apache.flink.agenticstreams.api.context.RunnerContext",
        ],
    }


def test_failure_strategy_round_trips_in_plan_json() -> None:
    serialized = _plan_dump_json(_java_action_plan())
    payload = json.loads(serialized)

    assert (
        payload["config"]["conf_data"][
            "action.trigger-condition.evaluate-failure-strategy"
        ]
        == "FAIL"
    )
    restored = AgentPlan.model_validate_json(serialized)
    assert (
        restored.config.get(AgentExecutionOptions.CONDITION_EVALUATION_FAILURE_STRATEGY)
        is ConditionEvaluationFailureStrategy.FAIL
    )


def test_python_plan_with_python_action_has_expected_exec_shape() -> None:
    """Pin the wire shape of a Python-target action's ``exec`` block."""
    plan = _python_action_plan()
    parsed = json.loads(_plan_dump_json(plan))
    exec_block = parsed["actions"]["handle"]["exec"]

    assert exec_block == {
        "func_type": "PythonFunction",
        "module": _dummy_action.__module__,
        "qualname": _dummy_action.__qualname__,
    }


# ── Plan JSON round-trip (Python side) ──────────────────────────────────


def test_python_plan_with_java_action_round_trips_through_json() -> None:
    plan = _java_action_plan()
    json_str = _plan_dump_json(plan)
    restored = AgentPlan.model_validate_json(json_str)

    action = restored.actions["handle"]
    assert isinstance(action.exec, PlanJavaFunction)
    assert action.exec.qualname == "com.example.Handlers"
    assert action.exec.method_name == "handle"
    assert action.trigger_conditions == [
        InputEvent.EVENT_TYPE,
        "attributes.ready == true",
    ]
    assert list(action.exec.parameter_types) == [
        "org.apache.flink.agenticstreams.api.Event",
        "org.apache.flink.agenticstreams.api.context.RunnerContext",
    ]


def test_python_plan_with_python_action_round_trips_through_json() -> None:
    plan = _python_action_plan()
    json_str = _plan_dump_json(plan)
    restored = AgentPlan.model_validate_json(json_str)

    action = restored.actions["handle"]
    assert isinstance(action.exec, PlanPythonFunction)
    assert action.exec.module == _dummy_action.__module__
    assert action.exec.qualname == _dummy_action.__qualname__


# ── Cross-language snapshot (Python writes / Java reads) ────────────────


def test_regenerate_python_plan_with_java_action_snapshot() -> None:
    if not _regenerate_enabled():
        pytest.skip("Set REGENERATE_SNAPSHOTS=1 to refresh.")

    target = _SNAPSHOT_DIR / "python" / "agent_plan_with_java_action.json"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(_plan_dump_json(_java_action_plan()) + "\n")


def test_python_plan_with_java_action_snapshot_is_stable() -> None:
    snapshot_path = _SNAPSHOT_DIR / "python" / "agent_plan_with_java_action.json"
    assert snapshot_path.exists(), (
        f"Python plan snapshot missing from {snapshot_path}. "
        f"Regenerate with REGENERATE_SNAPSHOTS=1 and commit alongside the test."
    )

    actual = json.loads(_plan_dump_json(_java_action_plan()))
    expected = json.loads(snapshot_path.read_text())
    assert actual == expected, (
        "Python plan-with-Java-action JSON drifted from committed snapshot."
    )


def test_python_can_deserialize_java_plan_with_python_action() -> None:
    """Java produces a plan referencing a Python action; Python must read it back."""
    snapshot = _SNAPSHOT_DIR / "java" / "agent_plan_with_python_action.json"
    assert snapshot.exists(), (
        f"Java plan snapshot missing from {snapshot}. "
        f"Regenerate the Java side with -Dregenerate.snapshots=true "
        f"and commit alongside this test."
    )

    json_str = snapshot.read_text()
    restored = AgentPlan.model_validate_json(json_str)

    action = restored.actions["handle"]
    assert isinstance(action.exec, PlanPythonFunction), (
        f"Expected plan PythonFunction, got {type(action.exec).__name__}"
    )
    assert action.exec.module == _dummy_action.__module__
    assert action.exec.qualname == _dummy_action.__qualname__
    assert action.trigger_conditions == [
        InputEvent.EVENT_TYPE,
        "attributes.ready == true",
    ]


def test_python_can_deserialize_java_plan_with_internal_subagent() -> None:
    """Both languages read the same generic descriptor with a nested child plan."""
    snapshot = _SNAPSHOT_DIR / "java" / "agent_plan_with_internal_subagent.json"
    assert snapshot.exists(), (
        f"Java internal sub-agent plan snapshot missing from {snapshot}; "
        f"regenerate on the Java side with -Dregenerate.snapshots=true and commit it."
    )

    restored = AgentPlan.model_validate_json(snapshot.read_text())

    provider = restored.resource_providers[ResourceType.AGENT]["child"]
    from flink_agentic_streams.plan.resource_provider import JavaResourceProvider
    from flink_agentic_streams.plan.subagent import decode_plan

    assert isinstance(provider, JavaResourceProvider)
    assert provider.descriptor.language == "java"
    assert provider.descriptor.arguments["scope"] == "child"
    child_plan = decode_plan(provider.descriptor)
    assert "handle" in child_plan.actions


def test_java_action_plan_matches_runtime_wire_shape() -> None:
    handler_qualname = (
        "org.apache.flink.agenticstreams.runtime.operator."
        "CrossLanguageActionRuntimeTest$Handlers"
    )
    expected_parameter_types = [
        "org.apache.flink.agenticstreams.api.Event",
        "org.apache.flink.agenticstreams.api.context.RunnerContext",
    ]

    agent = Agent()
    agent.add_action(
        name="handle",
        trigger_conditions=[InputEvent.EVENT_TYPE],
        func=ApiJavaFunction(
            qualname=handler_qualname,
            method_name="handleInput",
            parameter_types=expected_parameter_types,
        ),
    )

    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    emitted = json.loads(_plan_dump_json(plan))

    handle_block = emitted["actions"]["handle"]
    assert handle_block["name"] == "handle"
    assert handle_block["trigger_conditions"] == [InputEvent.EVENT_TYPE]
    assert handle_block["config"] is None
    assert handle_block["exec"] == {
        "func_type": "JavaFunction",
        "qualname": handler_qualname,
        "method_name": "handleInput",
        "parameter_types": expected_parameter_types,
    }


def test_python_preserves_conf_data_types_and_event_ordering() -> None:
    json_str = json.dumps(
        {
            "actions": {
                "first": {
                    "name": "first",
                    "exec": {
                        "func_type": "PythonFunction",
                        "module": _dummy_action.__module__,
                        "qualname": _dummy_action.__qualname__,
                    },
                    "trigger_conditions": [InputEvent.EVENT_TYPE],
                    "config": None,
                },
                "second": {
                    "name": "second",
                    "exec": {
                        "func_type": "PythonFunction",
                        "module": _dummy_action.__module__,
                        "qualname": _dummy_action.__qualname__,
                    },
                    "trigger_conditions": [InputEvent.EVENT_TYPE],
                    "config": None,
                },
            },
            "resource_providers": {},
            "config": {
                "conf_data": {
                    "k_int": 1,
                    "k_float": 1.5,
                    "k_bool": True,
                    "k_str": "v1",
                }
            },
        }
    )
    restored = AgentPlan.model_validate_json(json_str)

    assert restored.config.conf_data == {
        "k_int": 1,
        "k_float": 1.5,
        "k_bool": True,
        "k_str": "v1",
    }
    assert list(restored.actions) == ["first", "second"]


def test_python_can_deserialize_java_plan_with_judge_router() -> None:
    """A JAVA-produced plan (committed snapshot) carrying the v2 LLM-judge router
    must deserialize on the Python side even though Python cannot register routers.

    Unlike a Python-out/Python-in roundtrip, this actually proves the cross-language
    claim: the snapshot is emitted by AgentPlanCrossLanguageTest on the Java side
    (regenerate with -Dregenerate.snapshots=true) and read here verbatim. The
    strategy travels as a language-neutral type tag, not a Java class name.
    """
    snapshot = _SNAPSHOT_DIR / "java" / "agent_plan_with_judge_router.json"
    assert snapshot.exists(), (
        f"Java judge-router plan snapshot missing from {snapshot}; regenerate on the"
        " Java side with -Dregenerate.snapshots=true and commit it."
    )
    restored = AgentPlan.model_validate_json(snapshot.read_text())
    assert ResourceType.MODEL_ROUTER in restored.resource_providers
    args = restored.resource_providers[ResourceType.MODEL_ROUTER][
        "router"
    ].descriptor.arguments
    assert args["strategy_type"] == "llm_judge"
    assert args["strategy_args"]["judge_model"] == "judge"
    assert "strategy_clazz" not in args  # identity is the tag, not a Java class


def test_python_can_deserialize_java_plan_with_decision_router() -> None:
    """A Java-produced plan carrying the decision-model router strategy must deserialize
    on the Python side: the strategy travels as the language-neutral tag
    ``decision_model`` with its arguments, and the decision model itself is an ordinary
    DECISION_MODEL resource provider. The snapshot holds two routers: ``router`` with the
    required arguments only, and ``router_full`` with every optional argument, which is
    the contract a Python implementation of the strategy reads.
    """
    snapshot = _SNAPSHOT_DIR / "java" / "agent_plan_with_decision_router.json"
    assert snapshot.exists(), (
        f"Java decision-router plan snapshot missing from {snapshot}; regenerate on the"
        " Java side with -Dregenerate.snapshots=true and commit it."
    )
    restored = AgentPlan.model_validate_json(snapshot.read_text())
    assert ResourceType.MODEL_ROUTER in restored.resource_providers
    assert "dm" in restored.resource_providers[ResourceType.DECISION_MODEL]
    assert "conn" in restored.resource_providers[ResourceType.DECISION_MODEL_CONNECTION]
    args = restored.resource_providers[ResourceType.MODEL_ROUTER][
        "router"
    ].descriptor.arguments
    assert args["strategy_type"] == "decision_model"
    assert args["strategy_args"]["decision_model"] == "dm"
    assert args["strategy_args"]["min_probability"] == 0.6
    assert args["candidate_descriptions"]["big"] == "code and sql"
    assert "strategy_clazz" not in args
    # Every optional strategy argument, with the key names and JSON types a Python
    # implementation of the strategy has to read.
    full = restored.resource_providers[ResourceType.MODEL_ROUTER][
        "router_full"
    ].descriptor.arguments["strategy_args"]
    assert full == {
        "decision_model": "dm",
        "instructions": "Pick the candidate that should answer.",
        "min_probability": 0.6,
        "max_context_chars": 4000,
    }
    assert isinstance(full["min_probability"], float)
    assert isinstance(full["max_context_chars"], int)


def test_python_can_deserialize_plan_with_java_model_router() -> None:
    """A Java agent may declare a MODEL_ROUTER resource (Java-side in-chat routing).

    Python routing execution is a follow-up, but the Python side must still
    deserialize such plans: a mixed job (Java router + any Python action) parses the
    whole resource map against ResourceType, so a missing enum member fails the job
    at operator open with a ValidationError.
    """
    provider = JavaResourceProvider(
        name="router",
        type=ResourceType.MODEL_ROUTER,
        descriptor=JavaResourceDescriptor(
            language="java",
            target_module="",
            target_clazz=("org.apache.flink.agenticstreams.plan.routing.ModelRouter"),
            arguments={"candidates": ["small", "big"]},
        ),
    )
    plan = AgentPlan(
        actions={},
        resource_providers={ResourceType.MODEL_ROUTER: {"router": provider}},
    )
    restored = AgentPlan.model_validate_json(_plan_dump_json(plan))
    assert ResourceType.MODEL_ROUTER in restored.resource_providers
    assert isinstance(
        restored.resource_providers[ResourceType.MODEL_ROUTER]["router"],
        JavaResourceProvider,
    )


def _internal_subagent_plan() -> AgentPlan:
    from flink_agentic_streams.api.subagent import (
        InternalSubagentResourceDescriptorBuilder,
    )

    child = Agent()
    child.add_action(
        name="handle",
        trigger_conditions=[InputEvent.EVENT_TYPE],
        func=_make_python_function_descriptor(),
    )
    root = Agent()
    root.add_resource(
        "child",
        ResourceType.AGENT,
        InternalSubagentResourceDescriptorBuilder()
        .agent(child)
        .description("Python child")
        .input_schema('{"type":"object","properties":{"question":{"type":"string"}}}')
        .build(),
    )
    return AgentPlan.from_agent(root, AgentConfiguration())


def test_python_internal_subagent_snapshot() -> None:
    """Java consumes the same generic descriptor emitted by Python compilation."""
    target = _SNAPSHOT_DIR / "python" / "agent_plan_with_internal_subagent.json"
    actual = _plan_dump_json(_internal_subagent_plan())
    if _regenerate_enabled():
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(actual + "\n")
    assert json.loads(target.read_text()) == json.loads(actual)


def _audit(ctx: HookContext) -> HookContext:
    return ctx


def test_python_hook_binding_snapshot() -> None:
    agent = Agent()
    agent.add_resource("audit", ResourceType.HOOK, Hook.from_callable(_audit))
    agent.add_hooks(
        HookTarget.tools(["search"]), hook_point=ToolHookPoint.PRE_CALL, hooks=["audit"]
    )
    agent.add_hooks(
        HookTarget.mcp_tools("github", "list_.*"),
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["audit"],
    )
    actual = _plan_dump_json(AgentPlan.from_agent(agent, AgentConfiguration()))
    target = _SNAPSHOT_DIR / "python" / "agent_plan_with_hook_binding.json"
    if _regenerate_enabled():
        target.write_text(actual + "\n")
    assert json.loads(target.read_text()) == json.loads(actual)


def test_python_can_read_java_hook_binding() -> None:
    source = (_SNAPSHOT_DIR / "java" / "agent_plan_with_hook_binding.json").read_text()
    plan = AgentPlan.model_validate_json(source)
    binding, mcp = plan.hook_bindings
    assert mcp.target == HookTarget.mcp_tools("github", "list_.*")
    assert binding.target == HookTarget.tools(["search"])
    assert binding.hook_point == ToolHookPoint.PRE_CALL
    assert binding.hooks == ("audit",)

    provider = plan.resource_providers[ResourceType.HOOK]["audit"]
    foreign = provider.model_copy(
        update={"module": "other", "clazz": "other.OtherHook"}
    )
    hook = foreign.provide(None, AgentConfiguration())
    assert isinstance(hook, PlanHook)
    assert isinstance(hook.function, PlanJavaFunction)
    assert hook.function.method_name == "audit"
