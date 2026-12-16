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

from flink_agents.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agents.api.resource_context import ResourceContext
from flink_agents.integrations.embedding_models.local import ollama_embedding_model
from flink_agents.integrations.embedding_models.local.ollama_embedding_model import (
    OllamaEmbeddingConnectionConfiguration,
    OllamaEmbeddingModelConnection,
    OllamaEmbeddingModelSetup,
    OllamaEmbeddingSetupConfiguration,
)
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.resource_provider import PythonResourceProvider

HOST = "http://ollama.example:11434"

# Numeric keep_alive values beyond Ollama's int64-nanosecond duration limit.
_KEEP_ALIVES_BEYOND_LIMIT = (9_223_372_037, -9_223_372_037, 1e10, 2**63 - 1, 2**1023)
_KEEP_ALIVE_LIMIT_MESSAGE = (
    "keep_alive: expected at most 9223372036 seconds in absolute value, got "
)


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
    with pytest.raises(ValueError, match="host"):
        OllamaEmbeddingConnectionConfiguration.from_arguments({})


@pytest.mark.parametrize(
    ("host", "message"),
    [
        ("", "host: expected a non-empty URL"),
        (11434, "host: expected a string"),
        (True, "host: expected a string"),
        (b"http://localhost:11434", "host: expected a string"),
        (["http://localhost:11434"], "host: expected a string"),
        (None, "host"),
    ],
)
def test_connection_rejects_invalid_host(host: Any, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=host)
    with pytest.raises(ValueError, match=message):
        OllamaEmbeddingConnectionConfiguration.from_arguments({"host": host})


def test_connection_rejects_empty_host_with_exact_message() -> None:
    message = "^host: expected a non-empty URL$"
    with pytest.raises(ValueError, match=message):
        OllamaEmbeddingConnectionConfiguration.from_arguments({"host": ""})
    with pytest.raises(ValueError, match=message):
        OllamaEmbeddingModelConnection(host="")


@pytest.mark.parametrize(
    "host",
    [
        "localhost:11434",
        "http://my_host:11434",
        "http://ollama.example:11434/base/",
        # Hostile URLs are not validated here; the client receives them as given.
        "http://",
        "http://:11434",
        "http://@",
        "   ",
    ],
)
def test_host_reaches_client_unchanged(host: str) -> None:
    provided = _provide(ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=host)
    direct = OllamaEmbeddingModelConnection(host=host)
    for connection in (provided, direct):
        assert connection.host == host
        with patch.object(ollama_embedding_model, "Client") as client_class:
            client_class.return_value.embed.return_value = EmbedResponse(
                embeddings=[[0.1]]
            )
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


def test_timeout_accepts_upper_bound() -> None:
    connection = _provide(
        ResourceName.EmbeddingModel.OLLAMA_CONNECTION,
        host=HOST,
        timeout=86_400,
    )
    assert connection.timeout == 86_400.0


def test_base_url_is_rejected() -> None:
    with pytest.raises(ValueError, match="base_url"):
        _provide(
            ResourceName.EmbeddingModel.OLLAMA_CONNECTION, host=HOST, base_url=HOST
        )


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("timeout", 0),
        ("timeout", -1),
        ("timeout", "abc"),
        ("timeout", True),
        ("timeout", None),
        ("timeout", 86_400.5),
        ("timeout", float("nan")),
        ("timeout", float("inf")),
        ("timeout", float("-inf")),
        ("timeout", "nan"),
        ("timeout", 10**400),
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
        ({"connection": 3}, "connection: expected a string"),
        ({"connection": "  "}, "Embedding model setup connection must not be blank."),
        ({"connection": "conn", "model": 3}, "model: expected a string"),
        (
            {"connection": "conn", "model": " "},
            "Embedding model setup model must not be blank.",
        ),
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
        (
            "keep_alive",
            ["5m"],
            "keep_alive: expected a duration string or number of seconds",
        ),
        *(
            (
                "keep_alive",
                value,
                "keep_alive: expected a duration string or number of seconds",
            )
            for value in (
                float("inf"),
                float("-inf"),
                10**400,
                -(10**400),
                2**1024 - 2**970,
            )
        ),
        *(
            ("keep_alive", value, _KEEP_ALIVE_LIMIT_MESSAGE)
            for value in _KEEP_ALIVES_BEYOND_LIMIT
        ),
        ("keep_alive", "", "keep_alive: expected a non-blank duration"),
        ("keep_alive", "   ", "keep_alive: expected a non-blank duration"),
        ("additional_kwargs", [1], "additional_kwargs"),
        ("additional_kwargs", None, "additional_kwargs"),
        ("additional_kwargs", {1: 2}, "additional_kwargs: expected string keys"),
        ("additional_kwargs", {"model": 3}, "model: expected a string"),
        (
            "additional_kwargs",
            {"model": " "},
            "Embedding model setup model must not be blank.",
        ),
        ("additional_kwargs", {"truncate": "yes"}, "truncate"),
        (
            "additional_kwargs",
            {"keep_alive": " "},
            "keep_alive: expected a non-blank duration",
        ),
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


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("truncate", "yes"),
        ("truncate", 1),
        ("keep_alive", True),
        ("keep_alive", ["5m"]),
        ("keep_alive", float("nan")),
        ("keep_alive", float("inf")),
        ("keep_alive", float("-inf")),
        # Integers that do not fit in a double, matching the Java BigInteger cases.
        ("keep_alive", 10**400),
        ("keep_alive", -(10**400)),
        ("keep_alive", 2**1024 - 2**970),
        *(("keep_alive", value) for value in _KEEP_ALIVES_BEYOND_LIMIT),
        ("keep_alive", ""),
        ("keep_alive", "  "),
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
    # 9_223_372_036 s is the largest whole-second duration Ollama accepts.
    [300, 1.5, -1, 0, 9_223_372_036, -9_223_372_036, "10m", "5m"],
)
def test_keep_alive_reaches_client_unchanged(
    client: MagicMock, keep_alive: float | str
) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(connection, keep_alive=keep_alive)
    assert setup.model_kwargs["keep_alive"] == keep_alive
    setup.embed("text")
    connection.embed("text", model="m", keep_alive=keep_alive)
    assert client.embed.call_count == 2
    for call in client.embed.call_args_list:
        assert call.kwargs["keep_alive"] == keep_alive
        assert type(call.kwargs["keep_alive"]) is type(keep_alive)


def test_additional_kwargs_override_named_parameters(client: MagicMock) -> None:
    connection = OllamaEmbeddingModelConnection(host=HOST)
    setup = _setup_over(
        connection,
        model="named",
        truncate=True,
        keep_alive="5m",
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
