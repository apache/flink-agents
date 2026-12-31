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
#  limitations under the License.
#################################################################################
"""Rerank resources survive declaration and plan serialization."""

from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import TextBlock
from flink_agentic_streams.api.decorators import (
    rerank_model_connection,
    rerank_model_setup,
)
from flink_agentic_streams.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider
from flink_agentic_streams.runtime.resource_cache import ResourceCache


class _RerankAgent(Agent):
    @rerank_model_connection
    @staticmethod
    def server() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.RerankModel.DASHSCOPE_CONNECTION, api_key="sk-test"
        )

    @rerank_model_setup
    @staticmethod
    def ranker() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.RerankModel.DASHSCOPE_SETUP,
            connection="server",
            model="qwen3-rerank",
            top_n=1,
        )


@pytest.mark.parametrize("declaration", ["decorators", "programmatic"])
def test_rerank_setups_share_one_connection_after_plan_round_trip(
    declaration: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    client = Mock()
    client.rerank.create.return_value = SimpleNamespace(
        results=[], usage=None, request_id=None
    )
    factory = Mock(return_value=client)
    monkeypatch.setattr(
        "flink_agentic_streams.integrations.common.dashscope.utils.create_client",
        factory,
    )
    if declaration == "decorators":
        agent = _RerankAgent()
    else:
        agent = Agent()
        agent.add_resource(
            "server", ResourceType.RERANK_MODEL_CONNECTION, _RerankAgent.server()
        )
        agent.add_resource("ranker", ResourceType.RERANK_MODEL, _RerankAgent.ranker())
    agent.add_resource(
        "second",
        ResourceType.RERANK_MODEL,
        ResourceDescriptor(
            clazz=ResourceName.RerankModel.DASHSCOPE_SETUP,
            connection="server",
            model="qwen3-vl-rerank",
            top_n=2,
        ),
    )

    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    restored = AgentPlan.model_validate_json(
        plan.model_dump_json(serialize_as_any=True)
    )
    providers = restored.resource_providers
    for kind, name in [
        (ResourceType.RERANK_MODEL_CONNECTION, "server"),
        (ResourceType.RERANK_MODEL, "ranker"),
    ]:
        provider = providers[kind][name]
        assert isinstance(provider, PythonResourceProvider)
        assert provider.descriptor == plan.resource_providers[kind][name].descriptor
    factory.assert_not_called()

    cache = ResourceCache(providers, AgentConfiguration())
    try:
        first = cache.get_resource("ranker", ResourceType.RERANK_MODEL)
        second = cache.get_resource("second", ResourceType.RERANK_MODEL)
        factory.assert_called_once()
        query = TextBlock(text="query")
        documents = [TextBlock(text="a"), TextBlock(text="b")]
        first.rerank(query, documents)
        first.close()
        client.close.assert_not_called()
        second.rerank(query, documents)
        factory.assert_called_once()
        assert [
            (call.kwargs["model"], call.kwargs["top_n"])
            for call in client.rerank.create.call_args_list
        ] == [("qwen3-rerank", 1), ("qwen3-vl-rerank", 2)]
    finally:
        cache.close()
    client.close.assert_called_once_with()
