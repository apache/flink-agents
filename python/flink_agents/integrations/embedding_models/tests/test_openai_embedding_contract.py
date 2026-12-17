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
"""Contract tests for the declared OpenAI embedding parameters."""

import threading
import time
from collections import UserDict
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace
from typing import Any
from unittest.mock import MagicMock, patch

import pytest
from openai import NOT_GIVEN

from flink_agents.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agents.api.resource_context import ResourceContext
from flink_agents.integrations.embedding_models import openai_embedding_model
from flink_agents.integrations.embedding_models.openai_embedding_model import (
    OpenAIEmbeddingModelSetup,
)
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.resource_provider import PythonResourceProvider
from flink_agents.runtime.resource_cache import ResourceCache

SECRET = "sk-secret-do-not-echo"
MODEL = "text-embedding-3-small"
MAX_INT = 2_147_483_647
CONNECTION = ResourceName.EmbeddingModel.OPENAI_CONNECTION
SETUP = ResourceName.EmbeddingModel.OPENAI_SETUP


def _provider(clazz: str, **arguments: Any) -> PythonResourceProvider:
    return PythonResourceProvider.get(
        "resource", ResourceDescriptor(clazz=clazz, **arguments)
    )


def _provide(
    clazz: str, context: ResourceContext | None = None, **arguments: Any
) -> Resource:
    """Construct a resource through the framework provider, as a plan does."""
    return _provider(clazz, **arguments).provide(
        context or MagicMock(spec=ResourceContext), AgentConfiguration()
    )


@pytest.fixture
def sdk() -> Iterator[MagicMock]:
    """Replace the OpenAI client class; its client answers with one vector."""
    with patch.object(openai_embedding_model, "OpenAI") as client_class:
        client_class.return_value.embeddings.create.return_value = SimpleNamespace(
            data=[SimpleNamespace(index=0, embedding=[0.5])], usage=None
        )
        yield client_class


def _open_setup(**arguments: Any) -> OpenAIEmbeddingModelSetup:
    connection = _provide(CONNECTION, api_key="test-key")
    connection.open()
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = _provide(
        SETUP, context, **{"connection": "conn", "model": MODEL, **arguments}
    )
    setup.open()
    return setup


@pytest.mark.parametrize(
    ("arguments", "sent"),
    [
        ({}, {}),
        # URLs are not validated; the SDK receives them as given.
        (
            {
                "base_url": "http://host/v1#f",
                "timeout": "2.5",
                "max_retries": 0,
                "organization": "org-1",
                "project": "proj-1",
            },
            {
                "base_url": "http://host/v1#f",
                "timeout": 2.5,
                "max_retries": 0,
                "organization": "org-1",
                "project": "proj-1",
            },
        ),
        ({"timeout": 0}, {"timeout": None}),
        (
            {"timeout": 2_147_483.647, "max_retries": MAX_INT},
            {"timeout": 2_147_483.647, "max_retries": MAX_INT},
        ),
    ],
    ids=["defaults", "explicit", "zero-timeout", "upper-limits"],
)
def test_connection_options_reach_sdk(
    sdk: MagicMock, arguments: dict[str, Any], sent: dict[str, Any]
) -> None:
    _provide(CONNECTION, api_key="test-key", **arguments).open()
    sdk.assert_called_once_with(
        **{
            "api_key": "test-key",
            "base_url": "https://api.openai.com/v1",
            "timeout": 30.0,
            "max_retries": 3,
            "organization": None,
            "project": None,
            **sent,
        }
    )


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("api_key", None),
        ("api_key", " "),
        ("api_key", [SECRET]),
        ("base_url", None),
        ("base_url", " "),
        ("base_url", 8080),
        ("organization", " "),
        ("project", 5),
        ("timeout", None),
        ("timeout", -1),
        ("timeout", 2_147_483.648),
        ("timeout", float("nan")),
        ("timeout", "soon"),
        ("max_retries", None),
        ("max_retries", -1),
        ("max_retries", MAX_INT + 1),
        ("max_retries", 1.5),
        ("request_timeout", 5),
        ("model", MODEL),
    ],
)
def test_invalid_connection_parameter_rejected(key: str, value: Any) -> None:
    with pytest.raises(ValueError, match=key) as error:
        _provide(CONNECTION, **{"api_key": SECRET, key: value})
    assert SECRET not in str(error.value)


def test_missing_api_key_rejected() -> None:
    with pytest.raises(TypeError, match="api_key"):
        _provide(CONNECTION)


def test_api_key_hidden_from_repr() -> None:
    assert SECRET not in repr(_provide(CONNECTION, api_key=SECRET))


def test_setup_defaults_reach_request(sdk: MagicMock) -> None:
    setup = _open_setup()
    assert setup.model_kwargs == {"model": MODEL, "encoding_format": "float"}
    setup.embed("hello")
    sdk.return_value.embeddings.create.assert_called_once_with(
        model=MODEL,
        input="hello",
        encoding_format="float",
        dimensions=NOT_GIVEN,
        user=NOT_GIVEN,
        extra_body=None,
    )


# UserDict is a Mapping but not a dict.
@pytest.mark.parametrize("mapping", [dict, UserDict])
def test_additional_kwargs_override_named_parameters(
    sdk: MagicMock, mapping: type
) -> None:
    entries = {
        "model": "override-model",
        "encoding_format": "float",
        "dimensions": MAX_INT,
        "user": None,
        "service_tier": "flex",
    }
    extras = mapping(entries)
    setup = _open_setup(
        encoding_format="base64",
        dimensions="256",
        user="named-user",
        additional_kwargs=extras,
    )
    assert dict(extras) == entries
    assert setup.model == "override-model"
    setup.embed("hello")
    sdk.return_value.embeddings.create.assert_called_once_with(
        model="override-model",
        input="hello",
        encoding_format="float",
        dimensions=MAX_INT,
        user=NOT_GIVEN,
        extra_body={"service_tier": "flex"},
    )


def test_per_call_values_override_setup_for_one_request(sdk: MagicMock) -> None:
    setup = _open_setup(
        dimensions=8, user="setup-user", additional_kwargs={"setup_only": 1}
    )
    setup.embed(
        "hello",
        model="per-call-model",
        encoding_format="base64",
        dimensions="256",
        additional_kwargs={"per_call": 2, "user": "per-call-user"},
    )
    setup.embed("hello", dimensions=None, user=None)
    setup.embed("hello")
    common = {"input": "hello", "encoding_format": "float"}
    assert [c.kwargs for c in sdk.return_value.embeddings.create.call_args_list] == [
        {
            **common,
            "model": "per-call-model",
            "encoding_format": "base64",
            "dimensions": 256,
            "user": "per-call-user",
            "extra_body": {"per_call": 2},
        },
        {
            **common,
            "model": MODEL,
            "dimensions": NOT_GIVEN,
            "user": NOT_GIVEN,
            "extra_body": {"setup_only": 1},
        },
        {
            **common,
            "model": MODEL,
            "dimensions": 8,
            "user": "setup-user",
            "extra_body": {"setup_only": 1},
        },
    ]


@pytest.mark.parametrize(
    ("key", "value", "message"),
    [
        ("model", 5, "model: expected a string"),
        ("encoding_format", "hex", "encoding_format: value is not in allowed values"),
        ("encoding_format", None, "encoding_format\n"),
        ("dimensions", 0, "dimensions: value is below"),
        ("dimensions", MAX_INT + 1, "dimensions: value is above"),
        ("dimensions", 256.0, "dimensions\n"),
        ("user", " ", "user: expected a non-blank string"),
        ("additional_kwargs", None, "additional_kwargs\n"),
        ("additional_kwargs", "not-a-map", "additional_kwargs\n"),
        ("additional_kwargs", {1: 2}, "additional_kwargs: expected string keys"),
        ("additional_kwargs", {"input": "x"}, "additional_kwargs: 'input' is set by"),
        ("additional_kwargs", {"dimensions": 0}, "dimensions: value is below"),
        ("timeout", 5, "timeout\n  Extra inputs are not permitted"),
    ],
)
def test_invalid_setup_parameter_rejected(key: str, value: Any, message: str) -> None:
    with pytest.raises(ValueError, match=message):
        _provide(SETUP, **{"connection": "conn", "model": MODEL, key: value})


# The per-call rules are the setup's, so a few values show that they are applied.
@pytest.mark.parametrize("content", ["hello", []], ids=["text", "empty-batch"])
@pytest.mark.parametrize(
    ("key", "value", "message"),
    [
        ("model", " ", "model must not be blank"),
        ("encoding_format", None, "encoding_format\n"),
        ("dimensions", 0, "dimensions: value is below"),
        ("user", 5, "user: expected a non-blank string"),
        ("additional_kwargs", None, "additional_kwargs\n"),
        ("additional_kwargs", {"input": "x"}, "additional_kwargs: 'input' is set by"),
        ("connection", "other", "Unknown embedding parameters: .'connection'"),
    ],
)
def test_invalid_per_call_value_sends_no_request(
    sdk: MagicMock, key: str, value: Any, message: str, content: str | list[str]
) -> None:
    setup = _open_setup()
    with pytest.raises(ValueError, match=message):
        setup.embed(content, **{key: value})
    sdk.return_value.embeddings.create.assert_not_called()


def test_unknown_per_call_key_named_without_value(sdk: MagicMock) -> None:
    setup = _open_setup()
    with pytest.raises(ValueError, match="'api_key'") as error:
        setup.embed("hello", api_key=SECRET)
    assert SECRET not in str(error.value)
    sdk.return_value.embeddings.create.assert_not_called()


def test_concurrent_calls_share_one_client(sdk: MagicMock) -> None:
    """The runtime opens a connection once, before its worker threads use it."""
    cache = ResourceCache(
        {
            ResourceType.EMBEDDING_MODEL_CONNECTION: {
                "conn": _provider(CONNECTION, api_key="test-key")
            },
            ResourceType.EMBEDDING_MODEL: {
                "setup": _provider(SETUP, connection="conn", model=MODEL)
            },
        }
    )
    client = sdk.return_value

    def create_client(**_: Any) -> MagicMock:
        time.sleep(0.05)  # Widen the race of a client created on the first request.
        return client

    sdk.side_effect = create_client
    threads = 4
    start = threading.Barrier(threads)
    setup = cache.get_resource("setup", ResourceType.EMBEDDING_MODEL)
    # Opening an open connection keeps its client.
    cache.get_resource("conn", ResourceType.EMBEDDING_MODEL_CONNECTION).open()

    def embed(_: int) -> list[float]:
        start.wait(timeout=10)
        return setup.embed("hello").embeddings

    with ThreadPoolExecutor(threads) as pool:
        assert list(pool.map(embed, range(threads))) == [[0.5]] * threads
    sdk.assert_called_once()
    client.close.assert_not_called()

    cache.close()
    client.close.assert_called_once_with()
