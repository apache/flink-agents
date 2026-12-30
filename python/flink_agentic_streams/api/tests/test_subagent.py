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
"""Tests registering sub-agents as AGENT resources."""

import json
import subprocess
import sys
import textwrap

import pytest
from pydantic import ValidationError

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceType
from flink_agentic_streams.api.tests.subagent_test_utils import (
    NestedTypedTestSubagentSetup,
    TestSubagentSetup,
    TypedTestSubagentSetup,
)

DECLARED_SCHEMA = '{"type":"object","properties":{"path":{"type":"string"}}}'


def test_external_implementations_import_without_plan_or_runtime() -> None:
    """The external setups used by E2E jobs depend only on public APIs."""
    script = textwrap.dedent("""
        import importlib.abc
        import sys

        class ApiOnlyImports(importlib.abc.MetaPathFinder):
            def find_spec(self, fullname, path=None, target=None):
                if fullname.startswith(("flink_agentic_streams.plan", "flink_agentic_streams.runtime")):
                    raise ImportError(f"External implementation imports {fullname}")

        sys.meta_path.insert(0, ApiOnlyImports())
        from flink_agentic_streams.e2e_tests.e2e_tests_integration.subagent_external_integration_agent import (
            InMemoryAsyncSubagentSetup,
            InMemoryDeferredSubagentSetup,
        )
        InMemoryAsyncSubagentSetup()
        InMemoryDeferredSubagentSetup()
    """)
    subprocess.run(
        [sys.executable, "-c", script], check=True, capture_output=True, text=True
    )


def test_duplicate_name_throws() -> None:
    """Registering a duplicate AGENT name raises."""
    agent = Agent()
    agent.add_resource(
        "reviewer",
        ResourceType.AGENT,
        ResourceDescriptor(
            clazz="flink_agentic_streams.api.tests.subagent_test_utils.TestSubagentSetup"
        ),
    )

    with pytest.raises(ValueError):
        agent.add_resource(
            "reviewer",
            ResourceType.AGENT,
            ResourceDescriptor(
                clazz="flink_agentic_streams.api.tests.subagent_test_utils.TestSubagentSetup"
            ),
        )


def test_multiple_subagents_registered() -> None:
    """Multiple distinct AGENT resources coexist."""
    agent = Agent()
    reviewer = ResourceDescriptor(
        clazz="flink_agentic_streams.api.tests.subagent_test_utils.TestSubagentSetup"
    )
    coder = ResourceDescriptor(
        clazz="flink_agentic_streams.api.tests.subagent_test_utils.TestSubagentSetup"
    )

    agent.add_resource("reviewer", ResourceType.AGENT, reviewer)
    agent.add_resource("coder", ResourceType.AGENT, coder)

    agent_resources = agent.resources[ResourceType.AGENT]
    assert len(agent_resources) == 2
    assert agent_resources["reviewer"] is reviewer
    assert agent_resources["coder"] is coder


def test_a_setup_that_declares_nothing_states_no_shape_for_its_arguments() -> None:
    """Without declared metadata, a sub-agent states no shape for its arguments."""
    setup = TestSubagentSetup()

    assert setup.description == ""
    assert setup.input_type() is object
    assert setup.result_type() is object
    assert setup.input_schema is None


def test_declared_metadata_is_kept_verbatim() -> None:
    """A declared description and input schema reach the caller unchanged."""
    setup = TestSubagentSetup(
        description="Reviews a file.", input_schema=DECLARED_SCHEMA
    )

    assert setup.description == "Reviews a file."
    assert setup.input_schema == DECLARED_SCHEMA


def test_a_blank_input_schema_is_rejected() -> None:
    """A blank input schema would leave the caller with nothing to fill in."""
    with pytest.raises(ValidationError, match="input schema must not be blank"):
        TestSubagentSetup(input_schema=" ")


def test_an_input_type_is_rendered_as_the_input_schema() -> None:
    """A declared argument type is rendered, so it need not be written out.

    The derived schema is a cross-language contract, pinned here and in the Java
    mirror test on which properties a model must send and the JSON type of each.
    ``path`` and ``payload`` have no default so a model must send them, ``lines``
    has one so it may be omitted, and a ``bytes`` field renders as
    ``string``/``binary``.
    """
    schema = json.loads(TypedTestSubagentSetup().input_schema)
    properties = schema["properties"]

    assert set(schema["required"]) == {"path", "payload"}
    assert properties["path"]["type"] == "string"
    assert properties["lines"]["type"] == "integer"
    assert properties["payload"]["type"] == "string"
    assert properties["payload"]["format"] == "binary"


def test_a_nested_object_carries_its_own_required_and_binary() -> None:
    """A nested model states its own required properties and binary type.

    The Java mirror test pins the same contract one level down: which properties
    a model must send, and the ``string``/``binary`` form of a ``bytes`` field.
    pydantic factors the nested model into ``$defs`` and points at it with
    ``$ref`` where Jackson inlines it under the property, but which properties
    are required and the type of each is the same on both sides, and that is what
    the cross-language contract pins.
    """
    schema = json.loads(NestedTypedTestSubagentSetup().input_schema)
    nested = schema["$defs"]["Nested"]

    assert set(schema["required"]) == {"id", "nested"}
    assert set(nested["required"]) == {"name", "blob"}
    assert nested["properties"]["count"]["type"] == "integer"
    assert nested["properties"]["blob"]["type"] == "string"
    assert nested["properties"]["blob"]["format"] == "binary"


def test_an_explicit_input_schema_wins_over_the_input_type() -> None:
    """What is written out is what gets declared, even next to a type."""
    setup = TypedTestSubagentSetup(input_schema=DECLARED_SCHEMA)

    assert setup.input_schema == DECLARED_SCHEMA


def test_an_input_type_that_is_not_a_model_is_rejected() -> None:
    """Only a pydantic model states a shape a schema can be rendered from."""

    class NotAModel(TestSubagentSetup):
        @classmethod
        def input_type(cls) -> type:
            return dict

    with pytest.raises(TypeError, match="is not supported"):
        NotAModel()


def test_the_declared_types_stay_out_of_the_plan_json() -> None:
    """The declared types drive behavior, so they must not leak into the plan."""
    dumped = json.loads(TypedTestSubagentSetup().model_dump_json())

    assert "input_type" not in dumped
    assert "result_type" not in dumped


def test_a_derived_input_schema_is_carried_by_the_plan_json() -> None:
    """The plan carries the schema a caller reads off the setup, derived or not."""
    dumped = json.loads(TypedTestSubagentSetup().model_dump_json())

    assert json.loads(dumped["input_schema"])["type"] == "object"


def test_the_metadata_serializes_under_the_cross_language_keys() -> None:
    """The plan JSON keys are a contract with the Java side, so they are pinned."""
    dumped = json.loads(
        TestSubagentSetup(
            description="Reviews a file.", input_schema=DECLARED_SCHEMA
        ).model_dump_json()
    )

    assert dumped["description"] == "Reviews a file."
    assert dumped["input_schema"] == DECLARED_SCHEMA
    assert "inputSchema" not in dumped


def test_shared_registration_accepts_descriptor() -> None:
    from unittest.mock import Mock

    from flink_agentic_streams.api.execution_environment import (
        AgentsExecutionEnvironment,
    )

    env = Mock(spec=AgentsExecutionEnvironment)
    env._resources = {kind: {} for kind in ResourceType}
    descriptor = ResourceDescriptor(
        clazz="flink_agentic_streams.api.tests.subagent_test_utils.TestSubagentSetup"
    )
    assert (
        AgentsExecutionEnvironment.add_resource(
            env, "reviewer", ResourceType.AGENT, descriptor
        )
        is env
    )
