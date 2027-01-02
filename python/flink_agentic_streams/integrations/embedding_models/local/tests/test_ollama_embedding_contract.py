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
"""Contract tests for the declared Ollama embedding parameters."""

from collections.abc import Iterator
from typing import Any
from unittest.mock import MagicMock, PropertyMock, patch

import pytest
from ollama import EmbedResponse

from flink_agentic_streams.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.integrations.embedding_models.local import (
    ollama_embedding_model,
)
from flink_agentic_streams.integrations.embedding_models.local.ollama_embedding_model import (
    OllamaEmbeddingConnectionConfiguration,
    OllamaEmbeddingModelConnection,
    OllamaEmbeddingModelSetup,
    OllamaEmbeddingSetupConfiguration,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider
from flink_agentic_streams.runtime.resource_cache import ResourceCache

HOST = "http://ollama.example:11434"


def _provide(
    clazz: str, context: ResourceContext | None = None, **arguments: Any
) -> Resource:
    """Construct a resource through the framework provider, as a plan does."""
    provider = PythonResourceProvider.get(
        "resource", ResourceDescriptor(clazz=clazz, **arguments)
    )
    return provider.provide(
        context or MagicMock(spec=ResourceContext), AgentConfiguration()
    )


def _setup_over(
    connection: OllamaEmbeddingModelConnection, **arguments: Any
) -> OllamaEmbeddingModelSetup:
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = _provide(
        ResourceName.EmbeddingModel.OLLAMA_SETUP,
        context,
        connection="conn",
        **arguments,
    )
    setup.open()
    return setup


@pytest.fixture
def client() -> Iterator[MagicMock]:
    """Patch the Ollama client and answer every embed with one vector."""
    with patch.object(
        OllamaEmbeddingModelConnection, "client", new_callable=PropertyMock
    ) as prop:
        prop.return_value.embed.return_value = EmbedResponse(embeddings=[[0.1]])
        yield prop.return_value


def test_connection_without_host_fails_at_creation() -> None:
    with pytest.raises(TypeError, match="host"):
        _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION)


@pytest.mark.parametrize(
    ("host", "message"),
    [
        ("", "host: expected a non-empty URL"),
        (11434, "host"),
        (None, "host"),
    ],
)
def test_connection_rejects_invalid_host(host: Any, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=host)


@pytest.mark.parametrize(
    "host",
    [
        "http://ollama.example:11434/base/",
        # URLs are not validated here; the client receives them as given.
        "http://:11434",
    ],
)
def test_host_reaches_client_unchanged(host: str) -> None:
    connection = _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=host)
    assert connection.host == host
    with patch.object(ollama_embedding_model, "Client") as client_class:
        client_class.return_value.embed.return_value = EmbedResponse(embeddings=[[0.1]])
        connection.embed("text", model="m")
    client_class.assert_called_once_with(host=host, timeout=60.0)


@pytest.mark.parametrize(
    ("arguments", "timeout"),
    [({}, 60.0), ({"timeout": 7}, 7.0), ({"timeout": "2.5"}, 2.5)],
)
def test_client_uses_host_and_timeout(
    arguments: dict[str, Any], timeout: float
) -> None:
    connection = _provide(
        ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=HOST, **arguments
    )
    assert connection.timeout == timeout
    with patch.object(ollama_embedding_model, "Client") as client_class:
        client_class.return_value.embed.return_value = EmbedResponse(embeddings=[[0.1]])
        connection.embed("text", model="m")
    client_class.assert_called_once_with(host=HOST, timeout=timeout)


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("timeout", 0),
        ("timeout", -1),
        ("timeout", "abc"),
        ("timeout", True),
        ("timeout", None),
        ("timeout", float("nan")),
        ("timeout", float("inf")),
        ("request_timeout", 10),
        ("think", True),
        ("name", "x"),
        ("base_url", HOST),
    ],
)
def test_connection_rejects_invalid_or_unknown_parameters(key: str, value: Any) -> None:
    with pytest.raises(ValueError, match=key):
        _provide(
            ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=HOST, **{key: value}
        )


@pytest.mark.parametrize(
    "arguments",
    [
        {},
        {"model": None},
        {"additional_kwargs": {"model": None}},
        {"model": "x", "additional_kwargs": {"model": None}},
    ],
)
def test_setup_model_defaults(arguments: dict[str, Any]) -> None:
    setup = _provide(
        ResourceName.EmbeddingModel.OLLAMA_SETUP, connection="conn", **arguments
    )
    assert setup.model == "nomic-embed-text"


@pytest.mark.parametrize(
    ("arguments", "message"),
    [
        ({"connection": 3}, "connection"),
        ({"connection": "  "}, "connection: value must not be blank"),
        ({"connection": "conn", "model": " "}, "model: value must not be blank"),
    ],
)
def test_setup_rejects_invalid_connection_or_model(
    arguments: dict[str, Any], message: str
) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(ResourceName.EmbeddingModel.OLLAMA_SETUP, **arguments)


@pytest.mark.parametrize(
    ("key", "value", "message"),
    [
        ("truncate", "yes", "truncate"),
        ("truncate", 1, "truncate"),
        ("truncate", None, "truncate"),
        (
            "keep_alive",
            True,
            "keep_alive: expected a duration string or number of seconds",
        ),
        (
            "keep_alive",
            float("nan"),
            "keep_alive: expected a duration string or number of seconds",
        ),
        ("additional_kwargs", [1], "additional_kwargs"),
        ("additional_kwargs", None, "additional_kwargs"),
        ("additional_kwargs", {1: 2}, "additional_kwargs: expected string keys"),
        ("additional_kwargs", {"model": " "}, "model: value must not be blank"),
        ("additional_kwargs", {"truncate": "yes"}, "truncate"),
        ("additional_kwargs", {"keep_alive": True}, "keep_alive"),
        ("think", True, "think"),
        ("name", "x", "name"),
        ("base_url", HOST, "base_url"),
    ],
)
def test_setup_rejects_invalid_or_unknown_parameters(
    key: str, value: Any, message: str
) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(
            ResourceName.EmbeddingModel.OLLAMA_SETUP,
            connection="conn",
            **{key: value},
        )


def test_setup_defaults_reach_request(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(connection)
    assert setup.model_kwargs == {"model": "nomic-embed-text", "truncate": True}
    setup.embed("text")
    client.embed.assert_called_once_with(
        model="nomic-embed-text",
        input="text",
        truncate=True,
        keep_alive=None,
        options={},
    )


def test_setup_values_reach_request(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(
        connection,
        model="all-minilm",
        truncate=False,
        keep_alive="5m",
        additional_kwargs={"num_ctx": 512, "seed": 3},
    )
    assert setup.model_kwargs == {
        "model": "all-minilm",
        "truncate": False,
        "keep_alive": "5m",
        "num_ctx": 512,
        "seed": 3,
    }
    setup.embed("text")
    client.embed.assert_called_once_with(
        model="all-minilm",
        input="text",
        truncate=False,
        keep_alive="5m",
        options={"num_ctx": 512, "seed": 3},
    )


def test_per_call_parameters_override_setup(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(
        connection,
        truncate=True,
        keep_alive="5m",
        additional_kwargs={"num_ctx": 512, "seed": 3},
    )
    setup.embed(
        "text",
        model="override",
        truncate=False,
        keep_alive="-1m",
        num_ctx=1024,
        temperature=0.5,
    )
    client.embed.assert_called_once_with(
        model="override",
        input="text",
        truncate=False,
        keep_alive="-1m",
        options={"num_ctx": 1024, "seed": 3, "temperature": 0.5},
    )


def test_flat_overrides_are_converted_and_isolated_per_call(client: MagicMock) -> None:
    setup = _setup_over(
        OllamaEmbeddingModelConnection(host=HOST),
        keep_alive="5m",
        additional_kwargs={"model": "123"},
    )
    setup.embed("first", model="456", truncate="false", num_ctx=2048)
    setup.embed("second", keep_alive=None)
    setup.embed("third")

    requests = [call.kwargs for call in client.embed.call_args_list]
    assert [request["model"] for request in requests] == ["456", "123", "123"]
    assert [request["truncate"] for request in requests] == [False, True, True]
    assert [request["keep_alive"] for request in requests] == ["5m", None, "5m"]
    assert [request["options"] for request in requests] == [{"num_ctx": 2048}, {}, {}]


def test_direct_connection_allows_null_truncate_but_not_strings(
    client: MagicMock,
) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    connection.embed("first", model="m", truncate=None, num_ctx=2048)
    with pytest.raises(ValueError, match="truncate"):
        connection.embed("second", model="m", truncate="false")
    client.embed.assert_called_once_with(
        model="m",
        input="first",
        truncate=None,
        keep_alive=None,
        options={"num_ctx": 2048},
    )


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("truncate", None),
        ("keep_alive", float("inf")),
        ("input", "replacement"),
        ("additional_kwargs", None),
        ("additional_kwargs", {}),
        ("additional_kwargs", {"num_ctx": 2048}),
    ],
)
def test_invalid_setup_extras_and_flat_overrides_fail_before_dispatch(
    key: str, value: Any
) -> None:
    overrides = {key: value, "num_ctx": 2048}
    with pytest.raises(ValueError, match=key) as setup_error:
        _provide(
            ResourceName.EmbeddingModel.OLLAMA_SETUP,
            connection="conn",
            additional_kwargs=overrides,
        )
    assert "num_ctx" not in str(setup_error.value)

    connection = MagicMock(spec=OllamaEmbeddingModelConnection)
    setup = _setup_over(connection)
    with pytest.raises(ValueError, match=key) as call_error:
        setup.embed([], **overrides)
    assert "num_ctx" not in str(call_error.value)
    connection.embed.assert_not_called()


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("truncate", "yes"),
        ("keep_alive", True),
        ("keep_alive", float("nan")),
    ],
)
def test_wrong_typed_call_parameters_fail_before_client(
    client: MagicMock, key: str, value: Any
) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(connection)
    with pytest.raises(ValueError, match=f"^{key}:"):
        setup.embed("text", **{key: value})
    with pytest.raises(ValueError, match=f"^{key}:"):
        connection.embed("text", model="m", **{key: value})
    client.embed.assert_not_called()


@pytest.mark.parametrize(
    "keep_alive",
    [300, 1.5, 0, "5m"],
)
def test_keep_alive_reaches_client_unchanged(
    client: MagicMock, keep_alive: float | str
) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(connection, keep_alive=keep_alive)
    assert setup.model_kwargs["keep_alive"] == keep_alive
    setup.embed("text")
    client.embed.assert_called_once()
    assert client.embed.call_args.kwargs["keep_alive"] == keep_alive


def test_additional_kwargs_override_controls_before_validation(
    client: MagicMock,
) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(
        connection,
        model=" ",
        truncate="invalid",
        keep_alive=float("inf"),
        additional_kwargs={
            "model": "extra",
            "truncate": False,
            "keep_alive": 120,
            "num_ctx": 512,
        },
    )
    assert setup.model == "extra"
    assert setup.additional_kwargs == {"num_ctx": 512}
    assert setup.model_kwargs == {
        "model": "extra",
        "truncate": False,
        "keep_alive": 120,
        "num_ctx": 512,
    }
    setup.embed("text")
    client.embed.assert_called_once_with(
        model="extra",
        input="text",
        truncate=False,
        keep_alive=120,
        options={"num_ctx": 512},
    )


def test_additional_kwargs_none_override_clears_keep_alive() -> None:
    setup = _provide(
        ResourceName.EmbeddingModel.OLLAMA_SETUP,
        connection="conn",
        keep_alive="5m",
        additional_kwargs={"keep_alive": None},
    )
    assert "keep_alive" not in setup.model_kwargs


def test_setup_configuration_resource_names() -> None:
    assert (
        OllamaEmbeddingConnectionConfiguration.RESOURCE_NAME
        == ResourceName.EmbeddingModel.OLLAMA_CONNECTION
    )
    assert (
        OllamaEmbeddingSetupConfiguration.RESOURCE_NAME
        == ResourceName.EmbeddingModel.OLLAMA_SETUP
    )
    assert OllamaEmbeddingModelSetup.resource_type() == ResourceType.EMBEDDING_MODEL


def test_connection_close_before_client_init_is_noop() -> None:
    """Closing before the client is lazily created does not allocate one."""
    conn = OllamaEmbeddingModelConnection(host=HOST)
    with patch.object(ollama_embedding_model, "Client") as client_cls:
        conn.close()
    client_cls.assert_not_called()
    assert conn._OllamaEmbeddingModelConnection__client is None


def test_connection_close_releases_client_and_is_idempotent() -> None:
    """close() closes the underlying httpx.Client, clears it, and can repeat."""
    conn = OllamaEmbeddingModelConnection(host=HOST)
    client = conn.client
    assert not client._client.is_closed

    conn.close()
    assert client._client.is_closed
    assert conn._OllamaEmbeddingModelConnection__client is None

    conn.close()
    assert conn._OllamaEmbeddingModelConnection__client is None

    reopened = conn.client
    assert reopened is not client
    assert not reopened._client.is_closed
    conn.close()
    assert reopened._client.is_closed
    assert conn._OllamaEmbeddingModelConnection__client is None


def test_connection_close_clears_client_even_if_sdk_close_raises() -> None:
    """A failure in underlying client close() propagates while still clearing __client."""
    conn = OllamaEmbeddingModelConnection(host=HOST)
    mock_http = MagicMock()
    mock_http.close.side_effect = RuntimeError("transport close failed")
    mock_client = MagicMock(spec=["_client"])
    mock_client._client = mock_http
    conn._OllamaEmbeddingModelConnection__client = mock_client

    with pytest.raises(RuntimeError, match="transport close failed"):
        conn.close()

    mock_http.close.assert_called_once_with()
    assert conn._OllamaEmbeddingModelConnection__client is None
    conn.close()
    mock_http.close.assert_called_once_with()


def test_resource_cache_close_closes_ollama_embedding_connection() -> None:
    """ResourceCache.close() closes the Ollama embedding client on operator shutdown."""
    descriptor = ResourceDescriptor(
        clazz=ResourceName.EmbeddingModel.OLLAMA_CONNECTION,
        host=HOST,
    )
    provider = PythonResourceProvider.get(
        "ollama_embed_conn", descriptor, ResourceType.EMBEDDING_MODEL_CONNECTION
    )
    cache = ResourceCache(
        {ResourceType.EMBEDDING_MODEL_CONNECTION: {"ollama_embed_conn": provider}}
    )
    conn = cache.get_resource(
        "ollama_embed_conn", ResourceType.EMBEDDING_MODEL_CONNECTION
    )
    assert isinstance(conn, OllamaEmbeddingModelConnection)

    client = conn.client
    assert not client._client.is_closed

    cache.close()

    assert client._client.is_closed
    assert conn._OllamaEmbeddingModelConnection__client is None
