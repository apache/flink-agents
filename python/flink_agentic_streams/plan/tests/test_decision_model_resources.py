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
"""Decision resources survive declaration and plan serialization."""

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.decorators import (
    decision_model_connection,
    decision_model_setup,
)
from flink_agentic_streams.api.resource import (
    JavaResourceDescriptor,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider


class DecisionAgent(Agent):
    @decision_model_connection
    @staticmethod
    def connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.DecisionModel.TYPESAFE_CONNECTION,
            api_key="test-key",
        )

    @decision_model_setup
    @staticmethod
    def decision() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.DecisionModel.TYPESAFE_SETUP,
            connection="connection",
            model="test-model",
        )


@pytest.mark.parametrize("declaration", ["decorators", "programmatic"])
def test_decision_resources_survive_plan_round_trip(declaration: str) -> None:
    if declaration == "decorators":
        agent = DecisionAgent()
    else:
        agent = Agent()
        agent.add_resource(
            "connection",
            ResourceType.DECISION_MODEL_CONNECTION,
            DecisionAgent.connection(),
        )
        agent.add_resource(
            "decision", ResourceType.DECISION_MODEL, DecisionAgent.decision()
        )

    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    restored = AgentPlan.model_validate_json(plan.model_dump_json())

    for resource_type, name in [
        (ResourceType.DECISION_MODEL_CONNECTION, "connection"),
        (ResourceType.DECISION_MODEL, "decision"),
    ]:
        provider = restored.resource_providers[resource_type][name]
        assert isinstance(provider, PythonResourceProvider)
        assert provider.type == resource_type
        assert (
            provider.descriptor
            == plan.resource_providers[resource_type][name].descriptor
        )
        assert provider.descriptor.language == "python"
    assert restored.resource_providers[ResourceType.DECISION_MODEL][
        "decision"
    ].descriptor.arguments == {"connection": "connection", "model": "test-model"}


@pytest.mark.parametrize(
    "resource_type",
    [ResourceType.DECISION_MODEL, ResourceType.DECISION_MODEL_CONNECTION],
)
def test_java_decision_implementations_are_rejected(
    resource_type: ResourceType,
) -> None:
    agent = Agent()
    agent.add_resource(
        "decision", resource_type, JavaResourceDescriptor(clazz="example.DecisionModel")
    )

    with pytest.raises(ValueError, match="Unsupported Java resource type"):
        AgentPlan.from_agent(agent, AgentConfiguration())
