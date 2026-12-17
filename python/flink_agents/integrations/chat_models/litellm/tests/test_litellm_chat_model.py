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
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
from unittest.mock import Mock

import pytest
from pydantic import BaseModel

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage, TextBlock, ToolResultBlock
from flink_agents.api.chat_result import TokenUsage
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.tools.tool import ToolMetadata
from flink_agents.integrations.chat_models.litellm.litellm_chat_model import (
    LiteLLMRouterChatModelConnection,
    LiteLLMRouterChatModelSetup,
)


@pytest.fixture(autouse=True)
def offline_sdk(monkeypatch):
    monkeypatch.setenv("LITELLM_LOCAL_MODEL_COST_MAP", "True")


@pytest.fixture
def endpoint():
    requests = []
    done = Event()

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            requests.append(
                json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            )
            if self.path.startswith("/timeout/"):
                done.wait(timeout=5)
                return
            if self.path.startswith("/fail/") or (
                self.path.startswith("/retry/") and len(requests) == 1
            ):
                self.send_response(429)
                self.send_header("Content-Type", "application/json")
                self.send_header("Retry-After", "0")
                self.end_headers()
                self.wfile.write(
                    b'{"error":{"message":"busy","code":"rate_limit_exceeded"}}'
                )
                return
            message = {"role": "assistant", "content": "Paris"}
            finish = "stop"
            if (
                requests[-1].get("tools")
                and requests[-1]["messages"][-1]["role"] != "tool"
            ):
                message = {
                    "role": "assistant",
                    "content": None,
                    "tool_calls": [
                        {
                            "id": "call-1",
                            "type": "function",
                            "function": {
                                "name": "capital",
                                "arguments": '{"country":"France"}',
                            },
                        }
                    ],
                }
                finish = "tool_calls"
            if requests[-1].get("response_format"):
                message["content"] = '{"city":"Paris"}'
            payload = json.dumps(
                {
                    "id": "chatcmpl-test",
                    "object": "chat.completion",
                    "created": 1,
                    "model": "backend-model",
                    "choices": [
                        {
                            "index": 0,
                            "message": message,
                            "finish_reason": finish,
                        }
                    ],
                    "usage": {
                        "prompt_tokens": 7,
                        "completion_tokens": 1,
                        "total_tokens": 8,
                    },
                }
            ).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05})
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}/v1", requests
        finally:
            done.set()
            server.shutdown()
            thread.join()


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


def _deployment(url, group, model, route="ok") -> dict:
    return {
        "model_name": group,
        "litellm_params": {
            "model": f"openai/{model}",
            "api_base": f"{url.removesuffix('/v1')}/{route}/v1",
            "api_key": "fake",
            "max_retries": 0,
        },
    }


@pytest.mark.parametrize("route", ["fail", "retry", "exhaust"])
def test_router_retries_and_fallbacks(endpoint, route):
    from litellm import RateLimitError

    url, requests = endpoint
    retry = route == "retry"
    connection = LiteLLMRouterChatModelConnection(
        model_list=[
            _deployment(url, "primary", "gpt-4o", "retry" if retry else "fail"),
            _deployment(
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
            _deployment(url, "primary", name) for name in ("gpt-4o", "gpt-4o-mini")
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
    primary = _deployment(url, "primary", "gpt-4o", "timeout")
    primary["litellm_params"]["timeout"] = 0.3
    connection = LiteLLMRouterChatModelConnection(
        model_list=[primary, _deployment(url, "backup", "gpt-4o-mini")],
        router_kwargs={"fallbacks": [{"primary": ["backup"]}]},
    )
    connection.open()
    try:
        result = connection.chat([ChatMessage.user("hello")], model="primary")
        assert result.text == "Paris"
        assert [r["model"] for r in requests] == ["gpt-4o", "gpt-4o-mini"]
    finally:
        connection.close()


class Capital(BaseModel):
    city: str


@pytest.fixture
def fallback_setup(endpoint):
    url, _ = endpoint
    conn = LiteLLMRouterChatModelConnection(
        model_list=[
            _deployment(url, "primary", "gpt-4o", "fail"),
            _deployment(url, "backup", "gpt-4o-mini"),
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
