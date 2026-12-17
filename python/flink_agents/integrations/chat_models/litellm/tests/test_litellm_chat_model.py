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
import sys
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import Mock

import pytest

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage, TextBlock, ToolResultBlock
from flink_agents.api.chat_result import TokenUsage
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.tools.tool import ToolMetadata
from flink_agents.integrations.chat_models.litellm.litellm_chat_model import (
    LiteLLMRouterChatModelConnection,
    LiteLLMRouterChatModelSetup,
)
from flink_agents.integrations.chat_models.litellm.tests.fake_provider import (
    Capital,
    deployment,
    serve_endpoint,
)

endpoint = pytest.fixture(serve_endpoint)


@pytest.fixture(autouse=True)
def offline_sdk(monkeypatch):
    monkeypatch.setenv("LITELLM_LOCAL_MODEL_COST_MAP", "True")


def test_text_chat_through_router(endpoint):
    url, requests = endpoint
    connection = LiteLLMRouterChatModelConnection(
        model_list=[
            {
                "model_name": "primary",
                "litellm_params": {
                    "model": "openai/gpt-4o",
                    "api_base": url,
                    "api_key": "fake",
                },
            }
        ]
    )
    config = connection.model_dump_json()
    context = Mock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = LiteLLMRouterChatModelSetup(
        connection="pool",
        model="primary",
        resource_context=context,
        additional_kwargs={"temperature": 0.4},
    )
    messages = [ChatMessage.system("Be brief"), ChatMessage.user("Capital of France?")]
    connection.open()
    try:
        setup.open()
        result = setup.chat(messages, temperature=0.2)
        assert result.text == "Paris"
        assert result.model == "backend-model"
        assert result.response_id == "chatcmpl-test"
        assert result.finish_reason == "stop"
        assert result.usage == TokenUsage(prompt_tokens=7, completion_tokens=1)
        setup.chat(messages)
        assert requests[0]["messages"] == [
            {"role": "system", "content": "Be brief"},
            {"role": "user", "content": "Capital of France?"},
        ]
        assert [r["temperature"] for r in requests] == [0.2, 0.4]
        assert requests[0]["model"] == "gpt-4o"
        assert connection.model_dump_json() == config
    finally:
        connection.close()
    connection.close()
    with pytest.raises(RuntimeError, match="Open the LiteLLM"):
        setup.chat(messages)
    assert len(requests) == 2


def test_missing_sdk(monkeypatch):
    monkeypatch.setitem(sys.modules, "litellm", None)
    connection = LiteLLMRouterChatModelConnection(
        model_list=[{"model_name": "primary"}]
    )
    with pytest.raises(ImportError, match=r"flink-agents\[litellm\]"):
        connection.open()


def test_setup_rejects_conflicting_model():
    with pytest.raises(ValueError, match="Reserved LiteLLM parameters"):
        LiteLLMRouterChatModelSetup(
            connection="pool", model="primary", additional_kwargs={"model": "other"}
        )


@pytest.mark.parametrize("route", ["fail", "retry", "exhaust"])
def test_router_retries_and_fallbacks(endpoint, route):
    from litellm import RateLimitError

    url, requests = endpoint
    retry = route == "retry"
    connection = LiteLLMRouterChatModelConnection(
        model_list=[
            deployment(url, "primary", "gpt-4o", "retry" if retry else "fail"),
            deployment(
                url, "backup", "gpt-4o-mini", "fail" if route == "exhaust" else "ok"
            ),
        ],
        router_kwargs={
            "num_retries": int(retry),
            "disable_cooldowns": True,
            "fallbacks": [{"primary": ["backup"]}],
        },
    )
    connection.open()
    try:
        if route == "exhaust":
            with pytest.raises(RateLimitError):
                connection.chat([ChatMessage.user("hello")], model="primary")
        else:
            assert (
                connection.chat([ChatMessage.user("hello")], model="primary").text
                == "Paris"
            )
        assert [r["model"] for r in requests] == [
            "gpt-4o",
            "gpt-4o" if retry else "gpt-4o-mini",
        ]
    finally:
        connection.close()


def test_custom_strategy_after_reconstruction(endpoint, monkeypatch):
    from litellm.router import CustomRoutingStrategyBase

    class PickDeployment(CustomRoutingStrategyBase):
        def __init__(self, router, index) -> None:
            self.router = router
            self.index = index

        def get_available_deployment(self, model, **kwargs: object) -> dict:
            return self.router.registry().deployments(model)[self.index]

    monkeypatch.setattr(
        sys.modules[__name__], "PickDeployment", PickDeployment, raising=False
    )
    url, requests = endpoint
    connection = LiteLLMRouterChatModelConnection(
        model_list=[
            deployment(url, "primary", name) for name in ("gpt-4o", "gpt-4o-mini")
        ],
        custom_strategy_class=f"{__name__}.PickDeployment",
        custom_strategy_args={"index": 1},
    )
    restored = LiteLLMRouterChatModelConnection.model_validate_json(
        connection.model_dump_json()
    )
    restored.open()
    try:
        restored.chat([ChatMessage.user("hello")], model="primary")
        assert [r["model"] for r in requests] == ["gpt-4o-mini"]
    finally:
        restored.close()


@pytest.mark.parametrize(
    "options",
    [
        {"router_kwargs": {"model_list": []}},
        {"router_kwargs": {"routing_strategy": "cost-based-routing"}},
        {
            "custom_strategy_class": "pkg.Strategy",
            "router_kwargs": {"routing_strategy": "least-busy"},
        },
        {"custom_strategy_args": {"index": 1}},
    ],
)
def test_invalid_options(options):
    with pytest.raises(ValueError, match="model_list|strategy"):
        LiteLLMRouterChatModelConnection(
            model_list=[{"model_name": "primary"}], **options
        )


def test_timeout_falls_back(endpoint):
    url, requests = endpoint
    primary = deployment(url, "primary", "gpt-4o", "timeout")
    primary["litellm_params"]["timeout"] = 0.3
    connection = LiteLLMRouterChatModelConnection(
        model_list=[primary, deployment(url, "backup", "gpt-4o-mini")],
        router_kwargs={"fallbacks": [{"primary": ["backup"]}]},
    )
    connection.open()
    try:
        result = connection.chat([ChatMessage.user("hello")], model="primary")
        assert result.text == "Paris"
        assert [r["model"] for r in requests] == ["gpt-4o", "gpt-4o-mini"]
    finally:
        connection.close()


@pytest.fixture
def fallback_setup(endpoint):
    url, _ = endpoint
    conn = LiteLLMRouterChatModelConnection(
        model_list=[
            deployment(url, "primary", "gpt-4o", "fail"),
            deployment(url, "backup", "gpt-4o-mini"),
        ],
        router_kwargs={
            "fallbacks": [{"primary": ["backup"]}],
            "disable_cooldowns": True,
        },
    )
    context = Mock(spec=ResourceContext)
    context.get_resource.return_value = conn
    setup = LiteLLMRouterChatModelSetup(
        connection="pool", model="primary", resource_context=context
    )
    conn.open()
    try:
        setup.open()
        yield setup
    finally:
        conn.close()


def test_tools_round_trip_through_backup(endpoint, fallback_setup):
    _, requests = endpoint
    tool = Mock(
        metadata=ToolMetadata(
            name="capital",
            description="Look up a capital",
            args_schema={
                "type": "object",
                "properties": {"country": {"type": "string"}},
            },
        )
    )
    messages = [ChatMessage.user("Capital of France?")]
    first = fallback_setup.chat(messages, tools=[tool])
    assert first.finish_reason == "tool_calls"
    (call,) = first.tool_calls
    assert (call.call_id, call.name, call.input) == (
        "call-1",
        "capital",
        {"country": "France"},
    )
    messages.extend(
        [
            first.message,
            ChatMessage.tool(
                ToolResultBlock(call_id=call.call_id, blocks=(TextBlock(text="Paris"),))
            ),
        ]
    )
    final = fallback_setup.chat(messages, tools=[tool])
    assert final.text == "Paris"
    assert final.model == "backend-model"
    assert final.metadata["model_group"] == "primary"
    assert requests[-1]["tools"][0]["function"]["name"] == "capital"
    assert requests[-1]["messages"][-2]["tool_calls"][0]["id"] == "call-1"
    assert requests[-1]["messages"][-1]["tool_call_id"] == "call-1"
    assert requests[-1]["messages"][-1]["content"] == "Paris"


def test_schema_through_backup(endpoint, fallback_setup):
    _, requests = endpoint
    schema = OutputSchema(output_schema=Capital)
    assert not fallback_setup.will_apply_native_structured_output(schema)
    result = fallback_setup.chat(
        [ChatMessage.user("Capital?")], tools=[], output_schema=schema
    )
    assert Capital.model_validate_json(result.text).city == "Paris"
    primary, backup = requests
    assert primary["response_format"] == backup["response_format"]
    assert backup["response_format"]["json_schema"]["schema"]["required"] == ["city"]


def test_overlapping_calls_and_isolated_close(endpoint):
    url, requests = endpoint
    config = {
        "model_list": [deployment(url, "primary", "gpt-4o", "parallel")],
        "router_kwargs": {"routing_strategy": "least-busy"},
    }
    first = LiteLLMRouterChatModelConnection(**config)
    second = LiteLLMRouterChatModelConnection(**config)
    first.open()
    try:
        second.open()
        first.close()
        with ThreadPoolExecutor(2) as pool:
            calls = [
                pool.submit(second.chat, [ChatMessage.user(str(i))], model="primary")
                for i in range(2)
            ]
            assert [call.result().text for call in calls] == ["Paris", "Paris"]
        assert len(requests) == 2
    finally:
        first.close()
        second.close()
