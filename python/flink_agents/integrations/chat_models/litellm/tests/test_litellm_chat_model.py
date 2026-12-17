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
from threading import Thread
from unittest.mock import Mock

import pytest

from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import TokenUsage
from flink_agents.api.resource_context import ResourceContext
from flink_agents.integrations.chat_models.litellm.litellm_chat_model import (
    LiteLLMRouterChatModelConnection,
    LiteLLMRouterChatModelSetup,
)


@pytest.fixture
def endpoint():
    requests = []

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            requests.append(
                json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            )
            payload = json.dumps(
                {
                    "id": "chatcmpl-test",
                    "object": "chat.completion",
                    "created": 1,
                    "model": "backend-model",
                    "choices": [
                        {
                            "index": 0,
                            "message": {"role": "assistant", "content": "Paris"},
                            "finish_reason": "stop",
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
            server.shutdown()
            thread.join()


def test_text_chat_through_router(endpoint, monkeypatch):
    monkeypatch.setenv("LITELLM_LOCAL_MODEL_COST_MAP", "True")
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
