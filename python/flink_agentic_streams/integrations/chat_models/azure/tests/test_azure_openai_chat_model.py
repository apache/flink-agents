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
import math
import os
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock, patch

import httpx2
import pytest
from openai import InternalServerError
from pydantic import ValidationError

from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.yaml.loader import build_agents
from flink_agentic_streams.integrations.chat_models.azure.azure_openai_chat_model import (
    AzureOpenAIChatModelConnection,
    AzureOpenAIChatModelSetup,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider
from flink_agentic_streams.plan.tools.function_tool import FunctionTool
from flink_agentic_streams.runtime.resource_cache import ResourceCache

CONNECTION_OPTIONS = {
    "api_key": "test-key",
    "api_version": "2024-10-21",
    "azure_endpoint": "https://example.openai.azure.com",
}

test_deployment = os.environ.get("TEST_AZURE_DEPLOYMENT")
api_key = os.environ.get("AZURE_OPENAI_API_KEY")
azure_endpoint = os.environ.get("AZURE_OPENAI_ENDPOINT")
api_version = os.environ.get("AZURE_OPENAI_API_VERSION")


@pytest.mark.integration
@pytest.mark.skipif(api_key is None, reason="AZURE_OPENAI_API_KEY is not set")
def test_azure_openai_chat_model() -> None:
    connection = AzureOpenAIChatModelConnection(
        api_key=api_key,
        azure_endpoint=azure_endpoint,
        api_version=api_version,
    )

    def get_resource(name: str, type: ResourceType) -> Resource:
        if type == ResourceType.CHAT_MODEL_CONNECTION:
            return connection
        else:
            return get_resource(name, ResourceType.TOOL)

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    chat_model = AzureOpenAIChatModelSetup(
        model=test_deployment,
        connection="azure_openai",
        resource_context=mock_ctx,
    )
    chat_model.open()
    response = chat_model.chat([ChatMessage.of(MessageRole.USER, "Hello!")])
    assert response is not None
    assert str(response).strip() != ""


def add(a: int, b: int) -> int:
    """Calculate the sum of a and b.

    Parameters
    ----------
    a : int
        The first operand
    b : int
        The second operand

    Returns:
    -------
    int:
        The sum of a and b
    """
    return a + b


@pytest.mark.integration
@pytest.mark.skipif(api_key is None, reason="AZURE_OPENAI_API_KEY is not set")
def test_azure_openai_chat_with_tools() -> None:
    connection = AzureOpenAIChatModelConnection(
        api_key=api_key,
        azure_endpoint=azure_endpoint,
        api_version=api_version,
    )

    def get_resource(name: str, type: ResourceType) -> Resource:
        if type == ResourceType.CHAT_MODEL_CONNECTION:
            return connection
        else:
            return FunctionTool(func=PythonFunction.from_callable(add))

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    chat_model = AzureOpenAIChatModelSetup(
        model=test_deployment,
        connection="azure_openai",
        tools=["add"],
        resource_context=mock_ctx,
    )
    chat_model.open()
    response = chat_model.chat(
        [
            ChatMessage.of(
                MessageRole.USER,
                "You MUST use the add tool to calculate: What is 377 + 688?",
            )
        ]
    )
    tool_calls = response.tool_calls
    assert len(tool_calls) == 1
    tool_call = tool_calls[0]
    assert add(**tool_call.input) == 1065


def test_model_field_roundtrip() -> None:
    """Verify `model` is preserved through pydantic dump/validate round-trip."""
    setup = AzureOpenAIChatModelSetup(connection="conn", model="test-deployment")
    restored = AzureOpenAIChatModelSetup.model_validate(setup.model_dump())
    assert restored.model == "test-deployment"


def test_connection_defaults_reach_client() -> None:
    conn = AzureOpenAIChatModelConnection(**CONNECTION_OPTIONS)
    assert "test-key" not in repr(conn)
    with conn.client as client:
        assert client.max_retries == 3
        assert client._client.timeout.read == 60.0


def test_zero_timeout_disables_client_timeout() -> None:
    """Keep zero-timeout semantics aligned with the Java OpenAI SDK."""
    conn = AzureOpenAIChatModelConnection(**CONNECTION_OPTIONS, timeout=0)
    with conn.client as client:
        assert client.timeout is None
        # OpenAI >= 3 wraps timeouts, so compare individual components.
        transport_timeout = client._client.timeout
        assert transport_timeout.connect is None
        assert transport_timeout.read is None
        assert transport_timeout.write is None
        assert transport_timeout.pool is None


def test_yaml_connection_sends_one_request_with_retries_disabled(
    tmp_path: Path,
) -> None:
    path = tmp_path / "azure.yaml"
    path.write_text(
        "agents:\n"
        "  - name: a\n"
        "    chat_model_connections:\n"
        "      - name: conn\n"
        "        clazz: azure_openai\n"
        "        api_key: test-key\n"
        "        api_version: '2024-10-21'\n"
        "        azure_endpoint: https://example.openai.azure.com\n"
        "        timeout: '1.5'\n"
        "        max_retries: '0'\n"
    )
    agents, _, _ = build_agents(path)
    descriptor = agents["a"].resources[ResourceType.CHAT_MODEL_CONNECTION]["conn"]
    conn = PythonResourceProvider.get("conn", descriptor).provide(
        MagicMock(spec=ResourceContext), AgentConfiguration()
    )
    with (
        conn.client,
        patch.object(
            httpx2.HTTPTransport, "handle_request", return_value=httpx2.Response(503)
        ) as send,
        pytest.raises(InternalServerError),
    ):
        conn.chat([ChatMessage.user("hi")], model="deployment")

    send.assert_called_once()
    request = send.call_args.args[0]
    assert request.url.host == "example.openai.azure.com"
    assert request.url.path == "/openai/deployments/deployment/chat/completions"
    assert request.url.params["api-version"] == "2024-10-21"
    assert request.headers["api-key"] == "test-key"
    assert request.extensions["timeout"]["read"] == 1.5


@pytest.mark.parametrize("key", list(CONNECTION_OPTIONS))
def test_required_options_are_non_blank_strings(key: str) -> None:
    options = CONNECTION_OPTIONS.copy()
    del options[key]
    with pytest.raises(ValidationError, match=key) as missing:
        AzureOpenAIChatModelConnection(**options)
    assert missing.value.errors()[0]["loc"] == (key,)
    assert "test-key" not in missing.value.json()
    for invalid in (None, "", "   ", 123, {"nested": "test-key"}):
        with pytest.raises(ValidationError, match=key) as error:
            AzureOpenAIChatModelConnection(**options, **{key: invalid})
        assert error.value.errors()[0]["loc"] == (key,)
        assert "test-key" not in error.value.json()


@pytest.mark.parametrize(
    ("argument", "value"),
    [
        ("timeout", None),
        ("timeout", math.nan),
        ("timeout", math.inf),
        ("timeout", -1),
        ("timeout", 2_147_483.648),
        ("timeout", True),
        ("max_retries", None),
        ("max_retries", -1),
        ("max_retries", True),
        ("max_retries", 1.0),
        ("max_retries", 2_147_483_648),
        ("max_retry", 1),
        ("default_headers", {"X-Test": 1}),
        ("default_headers", {"X-Test": "one", "x-test": "two"}),
        ("default_headers", {"Api-Key": "different"}),
        ("default_headers", {"X-Test": "secret\t"}),
        ("default_query", {"Api-Version": "old"}),
        ("default_query", {1: "invalid"}),
    ],
)
def test_invalid_connection_option(argument: str, value: Any) -> None:
    with pytest.raises(ValidationError, match=argument) as error:
        AzureOpenAIChatModelConnection(**CONNECTION_OPTIONS, **{argument: value})
    assert "test-key" not in error.value.json()
    assert "secret" not in error.value.json()


def test_only_effective_parameters_are_validated() -> None:
    """Setup extras can supply the deployment and replace invalid settings."""
    extras = {
        "model": "deployment",
        "temperature": "0",
        "max_completion_tokens": "1",
        "user": "alice",
    }
    setup = AzureOpenAIChatModelSetup(
        connection="conn",
        temperature=5,
        max_completion_tokens=-1,
        additional_kwargs=extras,
    )
    assert setup.model_kwargs == {
        "model": "deployment",
        "temperature": 0.0,
        "max_completion_tokens": 1,
        "user": "alice",
    }
    assert extras["temperature"] == "0"


def test_setup_requires_deployment() -> None:
    with pytest.raises(ValueError, match="model"):
        AzureOpenAIChatModelSetup(connection="conn")


@pytest.mark.parametrize(
    "key", ["messages", "tools", "output_schema", "additional_kwargs"]
)
def test_setup_rejects_request_fields_in_extras(key: str) -> None:
    with pytest.raises(ValueError, match=key):
        AzureOpenAIChatModelSetup(
            connection="conn", model="deployment", additional_kwargs={key: []}
        )


@pytest.mark.parametrize("extras", [None, {}, {"temperature": 0.5}])
def test_additional_kwargs_are_only_for_setup(extras: Any) -> None:
    connection = AzureOpenAIChatModelConnection(**CONNECTION_OPTIONS)
    connection._client = MagicMock()
    setup = AzureOpenAIChatModelSetup(connection="conn", model="deployment")
    setup._resolved_connection = connection
    messages = [ChatMessage.user("hi")]
    with pytest.raises(ValueError, match="additional_kwargs"):
        setup.chat(messages, tools=[], additional_kwargs=extras)
    with pytest.raises(ValueError, match="additional_kwargs"):
        connection.chat(messages, model="deployment", additional_kwargs=extras)
    connection.client.chat.completions.create.assert_not_called()


def test_connection_close_before_client_init_is_noop() -> None:
    """Closing before the client is lazily created does not allocate one."""
    conn = AzureOpenAIChatModelConnection(**CONNECTION_OPTIONS)
    with patch(
        "flink_agentic_streams.integrations.chat_models.azure.azure_openai_chat_model.AzureOpenAI"
    ) as client_cls:
        conn.close()
    client_cls.assert_not_called()
    assert conn._client is None


def test_connection_close_releases_client_and_is_idempotent() -> None:
    """close() closes the underlying AzureOpenAI client, clears it, and can repeat."""
    conn = AzureOpenAIChatModelConnection(**CONNECTION_OPTIONS)
    client = conn.client
    assert not client.is_closed()

    conn.close()
    assert client.is_closed()
    assert conn._client is None

    # A second close() is a no-op and does not re-close or raise.
    conn.close()
    assert conn._client is None

    # Accessing client after close() constructs a fresh open SDK client.
    reopened = conn.client
    assert reopened is not client
    assert not reopened.is_closed()
    conn.close()
    assert reopened.is_closed()
    assert conn._client is None


def test_connection_close_clears_client_even_if_sdk_close_raises() -> None:
    """A failure in SDK close() propagates while still clearing _client."""
    conn = AzureOpenAIChatModelConnection(**CONNECTION_OPTIONS)
    mock_client = MagicMock()
    mock_client.close.side_effect = RuntimeError("transport close failed")
    conn._client = mock_client

    with pytest.raises(RuntimeError, match="transport close failed"):
        conn.close()

    mock_client.close.assert_called_once_with()
    assert conn._client is None
    # Subsequent close() does not invoke the already-failed client again.
    conn.close()
    mock_client.close.assert_called_once_with()


def test_resource_cache_close_closes_azure_openai_connection() -> None:
    """ResourceCache.close() closes the AzureOpenAI client on operator shutdown."""
    descriptor = ResourceDescriptor(
        clazz=ResourceName.ChatModel.AZURE_OPENAI_CONNECTION,
        **CONNECTION_OPTIONS,
    )
    provider = PythonResourceProvider.get(
        "azure_conn", descriptor, ResourceType.CHAT_MODEL_CONNECTION
    )
    cache = ResourceCache(
        {ResourceType.CHAT_MODEL_CONNECTION: {"azure_conn": provider}}
    )
    conn = cache.get_resource("azure_conn", ResourceType.CHAT_MODEL_CONNECTION)
    assert isinstance(conn, AzureOpenAIChatModelConnection)

    client = conn.client
    assert not client.is_closed()

    cache.close()

    assert client.is_closed()
    assert conn._client is None
