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
from uuid import uuid4

import pytest

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.events.chat_event import ChatResponseEvent
from flink_agents.api.resource import ResourceDescriptor, ResourceName, ResourceType
from flink_agents.api.trace import ExecutionEntityTypes
from flink_agents.integrations.chat_models.litellm.tests.fake_provider import (
    Capital,
    deployment,
    serve_endpoint,
)
from flink_agents.plan.actions.chat_model_action import chat
from flink_agents.plan.resource_provider import PythonResourceProvider
from flink_agents.plan.tests.actions.test_model_routing import setup
from flink_agents.runtime.resource_cache import ResourceCache
from flink_agents.runtime.tests.test_flink_runner_context_reconcilable import (
    _close_runner_context,
    _create_runner_context,
    _FakeJavaRunnerContext,
    _run_async,
)

endpoint = pytest.fixture(serve_endpoint)


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize("target", ["big", "router"])
def test_litellm_replay(endpoint, monkeypatch, asynchronous, target):
    """Recover a failed primary and successful backup without repeating either call."""
    monkeypatch.setenv("LITELLM_LOCAL_MODEL_COST_MAP", "True")
    url, requests = endpoint
    connection = ResourceDescriptor(
        clazz=ResourceName.ChatModel.LITELLM_ROUTER_CONNECTION,
        model_list=[
            deployment(url, "primary", "gpt-4o", "fail"),
            deployment(url, "backup", "gpt-4o-mini"),
        ],
        router_kwargs={
            "fallbacks": [{"primary": ["backup"]}],
            "disable_cooldowns": True,
        },
    )
    model = ResourceDescriptor(
        clazz=ResourceName.ChatModel.LITELLM_ROUTER_SETUP,
        connection="pool",
        model="primary",
        structured_output_strategy="native",
    )
    providers = [
        PythonResourceProvider.get(name, desc).model_dump_json()
        for name, desc in [("pool", connection), ("big", model)]
    ]
    journal = _FakeJavaRunnerContext()
    request_id = uuid4()
    for _ in range(2):
        resources = {}
        for data in providers:
            provider = PythonResourceProvider.model_validate_json(data)
            resources[provider.type] = {provider.name: provider}
        cache = ResourceCache(resources)
        ctx, events, models, _memory = setup(chat_async=asynchronous)
        journal.current_call_index = 0
        runner = _create_runner_context(journal)
        try:
            models["big"] = cache.get_resource("big", ResourceType.CHAT_MODEL)
            ctx.durable_execute = runner.durable_execute
            ctx.durable_execute_async = runner.durable_execute_async
            _run_async(
                chat(
                    request_id,
                    target,
                    [ChatMessage.user("code")],
                    None,
                    OutputSchema(output_schema=Capital),
                    ctx,
                )
            )
            assert events[-1].structured_output.city == "Paris"
            assert events[-1].response.model == "backend-model"
            routes = [
                call.args[3]["providerMetadata"]
                for call in ctx.report_execution_succeeded.call_args_list
                if call.args[1] == ExecutionEntityTypes.LLM
            ]
            # Both the initial call and the structured output call used the backup.
            expected_route = {
                "requested_group": "primary",
                "reported_group": "backup",
                "fallback": True,
            }
            assert events[-1].response.metadata["provider_metadata"] == expected_route
            assert routes == [expected_route, expected_route]
            assert [req["model"] for req in requests] == ["gpt-4o", "gpt-4o-mini"] * 2
        finally:
            _close_runner_context(runner)
            cache.close()


def test_exhausted_sdk_retries_count_as_one_framework_attempt(endpoint, monkeypatch):
    monkeypatch.setenv("LITELLM_LOCAL_MODEL_COST_MAP", "True")
    url, requests = endpoint
    connection = ResourceDescriptor(
        clazz=ResourceName.ChatModel.LITELLM_ROUTER_CONNECTION,
        model_list=[deployment(url, "primary", "gpt-4o", "fail")],
        router_kwargs={"num_retries": 1, "disable_cooldowns": True},
    )
    model = ResourceDescriptor(
        clazz=ResourceName.ChatModel.LITELLM_ROUTER_SETUP,
        connection="pool",
        model="primary",
    )
    cache = ResourceCache(
        {
            ResourceType.CHAT_MODEL_CONNECTION: {
                "pool": PythonResourceProvider.get("pool", connection)
            },
            ResourceType.CHAT_MODEL: {"big": PythonResourceProvider.get("big", model)},
        }
    )
    ctx, events, models, _ = setup(retries=1)
    try:
        models["big"] = cache.get_resource("big", ResourceType.CHAT_MODEL)
        _run_async(chat(uuid4(), "big", [ChatMessage.user("hello")], None, None, ctx))
        assert events[-1].status == ChatResponseEvent.FAILED
        assert len(requests) == 4
        assert ctx.durable_execute.call_count == 2
    finally:
        cache.close()
