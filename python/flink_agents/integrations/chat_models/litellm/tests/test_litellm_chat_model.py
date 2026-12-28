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
    _routing_metadata,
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
            deployment(url, "primary", "gpt-4o"),
            deployment(url, "backup", "gpt-4o-mini"),
        ]
    )
    config = connection.model_dump_json()
    context = Mock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = LiteLLMRouterChatModelSetup(
        connection="pool",
        model="backup",
        resource_context=context,
        additional_kwargs={"model": "primary", "temperature": 0.4},
    )
    messages = [ChatMessage.system("Be brief"), ChatMessage.user("Capital of France?")]
    connection.open()
    try:
        setup.open()
        result = setup.chat(messages, model="backup", temperature=0.2)
        assert result.text == "Paris"
        assert result.metadata == {
            "model_group": "backup",
            "provider_metadata": {
                "requested_group": "backup",
                "reported_group": "backup",
                "fallback": False,
            },
        }
        assert result.model == "backend-model"
        assert result.response_id == "chatcmpl-test"
        assert result.finish_reason == "stop"
        assert result.usage == TokenUsage(prompt_tokens=7, completion_tokens=1)
        default_result = setup.chat(messages)
        assert default_result.metadata["provider_metadata"] == {
            "requested_group": "primary",
            "reported_group": "primary",
            "fallback": False,
        }
        assert requests[0]["messages"] == [
            {"role": "system", "content": "Be brief"},
            {"role": "user", "content": "Capital of France?"},
        ]
        assert [r["temperature"] for r in requests] == [0.2, 0.4]
        assert [r["model"] for r in requests] == ["gpt-4o-mini", "gpt-4o"]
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


@pytest.mark.parametrize(
    "options",
    [
        {"model": " "},
        {"model": "primary", "additional_kwargs": {"model": " "}},
    ],
)
def test_setup_rejects_blank_model(options):
    with pytest.raises(ValueError, match="model.*must not be blank"):
        LiteLLMRouterChatModelSetup(connection="pool", **options)


def test_invalid_call_overrides_are_rejected_before_dispatch(endpoint, fallback_setup):
    _, requests = endpoint
    messages = [ChatMessage.user("hello")]
    with pytest.raises(ValueError, match="model.*must not be blank"):
        fallback_setup.chat(messages, model=" ")
    with pytest.raises(ValueError, match="additional_kwargs"):
        fallback_setup.chat(messages, additional_kwargs={"model": "backup"})
    assert not requests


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
            result = connection.chat([ChatMessage.user("hello")], model="primary")
            assert result.text == "Paris"
            assert result.metadata == {
                "model_group": "primary",
                "provider_metadata": {
                    "requested_group": "primary",
                    "reported_group": "primary" if retry else "backup",
                    "fallback": not retry,
                },
            }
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
    primary, backup = requests
    assert primary["tools"] == backup["tools"]
    assert backup["tools"][0]["function"]["name"] == "capital"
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
    assert not primary.get("tools")
    assert not backup.get("tools")
    assert primary["response_format"] == backup["response_format"]
    assert backup["response_format"]["json_schema"]["schema"]["required"] == ["city"]


@pytest.mark.parametrize("source", ["defaults", "backup"])
@pytest.mark.parametrize(
    "option", [{"response_format": {"type": "text"}}, {"drop_params": True}]
)
def test_native_schema_conflict_before_dispatch(endpoint, source, option):
    url, requests = endpoint
    primary = deployment(url, "primary", "gpt-4o", "fail")
    backup = deployment(url, "backup", "gpt-4o-mini")
    options = {"fallbacks": [{"primary": ["backup"]}]}
    if source == "defaults":
        options["default_litellm_params"] = option
    else:
        backup["litellm_params"].update(option)
    conn = LiteLLMRouterChatModelConnection(
        model_list=[primary, backup], router_kwargs=options
    )
    conn.open()
    try:
        # Editing the descriptor cannot change the settings of the live Router.
        conn.router_kwargs.pop("default_litellm_params", None)
        conn.model_list[1]["litellm_params"].pop(next(iter(option)), None)
        with pytest.raises(ValueError, match=next(iter(option))):
            conn.chat(
                [ChatMessage.user("Capital?")],
                model="primary",
                output_schema=OutputSchema(output_schema=Capital),
            )
        assert not requests
        conn.chat([ChatMessage.user("Hello")], model="backup")
        assert len(requests) == 1
    finally:
        conn.close()


@pytest.mark.parametrize(
    "option",
    [
        {"response_format": {"type": "text"}},
        {"tools": [{"type": "function", "function": {"name": "unexpected"}}]},
        {"additional_drop_params": ["tools"]},
    ],
)
def test_fallback_overrides_rejected_before_dispatch(endpoint, option):
    url, requests = endpoint
    with pytest.raises(ValueError, match="fallbacks"):
        LiteLLMRouterChatModelConnection(
            model_list=[
                deployment(url, "primary", "gpt-4o", "fail"),
                deployment(url, "backup", "gpt-4o-mini"),
            ],
            router_kwargs={"fallbacks": [{"primary": [{"model": "backup", **option}]}]},
        )
    assert not requests


@pytest.mark.parametrize("source", ["defaults", "backup"])
def test_configured_tools_rejected_before_dispatch(endpoint, source):
    url, requests = endpoint
    primary = deployment(url, "primary", "gpt-4o", "fail")
    backup = deployment(url, "backup", "gpt-4o-mini")
    options = {"fallbacks": [{"primary": ["backup"]}]}
    tools = [{"type": "function", "function": {"name": "unexpected"}}]
    if source == "defaults":
        options["default_litellm_params"] = {"tools": tools}
    else:
        backup["litellm_params"]["tools"] = tools
    with pytest.raises(ValueError, match="tools"):
        LiteLLMRouterChatModelConnection(
            model_list=[primary, backup], router_kwargs=options
        )
    assert not requests


def test_revalidate_deployment_before_open(endpoint):
    url, requests = endpoint
    conn = LiteLLMRouterChatModelConnection(
        model_list=[deployment(url, "primary", "gpt-4o")]
    )
    conn.model_list[0]["litellm_params"]["tools"] = []
    with pytest.raises(ValueError, match="tools"):
        conn.open()
    assert not requests


def test_bound_tools_reject_silent_drops(endpoint, fallback_setup):
    _, requests = endpoint
    with pytest.raises(ValueError, match="drop_params"):
        fallback_setup.chat([ChatMessage.user("hi")], tools=[Mock()], drop_params=True)
    assert not requests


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


@pytest.mark.parametrize(
    "strategy", ["least-busy", "latency-based-routing", "usage-based-routing"]
)
def test_failed_open_leaves_no_strategy_callbacks(strategy):
    import litellm

    before = list(litellm.callbacks)
    conn = LiteLLMRouterChatModelConnection(
        model_list=[
            {"model_name": "bad", "litellm_params": {"model": "invalid-provider"}}
        ],
        router_kwargs={"routing_strategy": strategy},
    )
    with pytest.raises(litellm.BadRequestError):
        conn.open()
    conn.close()
    assert list(litellm.callbacks) == before


@pytest.mark.parametrize(
    "option",
    [
        {"additional_drop_params": ["response_format"]},
        {"additional_drop_params": ["response_format.json_schema"]},
        {"additional_drop_params": ["[response_format.json_schema"]},
        {"additional_drop_params": ["[tools"]},
        {"additional_drop_params": ["tools"]},
        {"additional_drop_params": ["tools[*].function.parameters"]},
        {"fallbacks": [{"primary": [{"model": "backup", "tools": []}]}]},
        {"stream": True},
        {"extra_body": {"stream": True}},
        {"extra_body": {"response_format": {"type": "text"}}},
        {"extra_body": {"messages": []}},
        {"routing_strategy": "cost-based-routing"},
    ],
)
def test_request_guards_cover_every_parameter_source(endpoint, fallback_setup, option):
    url, requests = endpoint
    primary = deployment(url, "primary", "gpt-4o")
    backup = deployment(url, "backup", "gpt-4o-mini")
    backup["litellm_params"].update(option)
    key = next(iter(option))
    with pytest.raises(ValueError, match=key):
        LiteLLMRouterChatModelConnection(model_list=[primary, backup])
    with pytest.raises(ValueError, match=key):
        LiteLLMRouterChatModelConnection(
            model_list=[primary], router_kwargs={"default_litellm_params": option}
        )
    with pytest.raises(ValueError, match=key):
        LiteLLMRouterChatModelSetup(
            connection="pool", model="primary", additional_kwargs=option
        )
    with pytest.raises(ValueError, match=key):
        fallback_setup.chat([ChatMessage.user("hi")], **option)
    assert not requests


def test_nested_strategy_rejected():
    with pytest.raises(ValueError, match="cost-based-routing"):
        LiteLLMRouterChatModelConnection(
            model_list=[deployment("http://localhost/v1", "primary", "gpt-4o")],
            router_kwargs={
                "routing_groups": [
                    {
                        "group_name": "expensive",
                        "models": ["primary"],
                        "routing_strategy": "cost-based-routing",
                    }
                ]
            },
        )


@pytest.mark.parametrize(
    ("route", "expected"),
    [
        ("missing", None),
        ("empty", TokenUsage(prompt_tokens=7, completion_tokens=0)),
    ],
)
def test_usage_when_counts_are_missing_or_zero(endpoint, route, expected):
    url, _ = endpoint
    conn = LiteLLMRouterChatModelConnection(
        model_list=[deployment(url, "primary", "gpt-4o", route)]
    )
    conn.open()
    try:
        assert conn.chat([ChatMessage.user("hi")], model="primary").usage == expected
    finally:
        conn.close()


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("routing_groups", ["bad"]),
        ("routing_groups", 1),
        ("default_litellm_params", 1),
    ],
)
def test_invalid_router_option_shape_names_field(key, value):
    with pytest.raises(ValueError, match=key):
        LiteLLMRouterChatModelConnection(
            model_list=[deployment("http://localhost/v1", "primary", "gpt-4o")],
            router_kwargs={key: value},
        )


@pytest.mark.parametrize("multiple_hops", [False, True])
def test_fallback_via_alias_with_same_model(endpoint, multiple_hops):
    url, requests = endpoint
    deployments = [
        deployment(url, "primary", "gpt-4o", "fail"),
        deployment(url, "backup", "gpt-4o"),
    ]
    fallbacks = [{"primary": ["alias"]}]
    if multiple_hops:
        deployments.append(deployment(url, "middle", "gpt-4o", "fail"))
        fallbacks = [{"primary": ["middle"]}, {"middle": ["alias"]}]
    connection = LiteLLMRouterChatModelConnection(
        model_list=deployments,
        router_kwargs={
            "model_group_alias": {"alias": "backup"},
            "fallbacks": fallbacks,
        },
    )
    connection.open()
    try:
        result = connection.chat([ChatMessage.user("hello")], model="primary")
        assert [r["model"] for r in requests] == ["gpt-4o"] * len(deployments)
        assert result.metadata == {
            "model_group": "primary",
            "provider_metadata": {
                "requested_group": "primary",
                "reported_group": "alias",
                "fallback": True,
            },
        }
    finally:
        connection.close()


@pytest.mark.parametrize("attempts", [None, True, -1, "1", 1.5])
def test_unknown_fallback_does_not_hide_group(attempts):
    response = Mock()
    response._hidden_params = {
        "additional_headers": {
            "x-litellm-model-group": "primary",
            "x-litellm-attempted-fallbacks": attempts,
            "unrelated": "ignored",
        }
    }
    assert _routing_metadata(response, "primary") == {
        "model_group": "primary",
        "provider_metadata": {
            "requested_group": "primary",
            "reported_group": "primary",
        },
    }


def test_missing_headers_and_multiple_fallbacks():
    response = Mock(spec=[])
    assert _routing_metadata(response, "primary") == {
        "model_group": "primary",
        "provider_metadata": {"requested_group": "primary"},
    }
    response._hidden_params = {
        "additional_headers": {
            "x-litellm-model-group": " ",
            "x-litellm-attempted-fallbacks": 2,
        }
    }
    assert _routing_metadata(response, "primary") == {
        "model_group": "primary",
        "provider_metadata": {
            "requested_group": "primary",
            "fallback": True,
        },
    }
