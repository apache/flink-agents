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
from pathlib import Path
from types import MappingProxyType, SimpleNamespace
from typing import Any
from unittest.mock import MagicMock, patch

import pytest
from openai import NOT_GIVEN

from flink_agentic_streams.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.yaml.loader import build_agents
from flink_agentic_streams.integrations.embedding_models import openai_embedding_model
from flink_agentic_streams.integrations.embedding_models.openai_embedding_model import (
    OpenAIEmbeddingModelSetup,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider
from flink_agentic_streams.runtime.resource_cache import ResourceCache

SECRET = "sk-secret-do-not-echo"
MODEL = "text-embedding-3-small"
MAX_INT = 2_147_483_647
CONNECTION = ResourceName.EmbeddingModel.OPENAI_CONNECTION
# Inner spaces and tabs and empty values are valid header text.
HEADERS = {
    "OpenAI-Organization": "org-1",
    "X-Space": "a b",
    "X-Tab": "a\tb",
    "X-Empty": "",
}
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
                "default_headers": HEADERS,
                "default_query": {"route": "shared"},
            },
            {
                "base_url": "http://host/v1#f",
                "timeout": 2.5,
                "max_retries": 0,
                "default_headers": HEADERS,
                "default_query": {"route": "shared"},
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
            "default_headers": None,
            "default_query": None,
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
        ("default_query", {"version": 1}),
        ("default_headers", "x"),
        ("default_headers", {"X-Key": 5}),
        ("default_headers", {5: "x"}),
        ("extra_headers", {"X-Api-Key": SECRET}),
        ("organization", "org-1"),
        ("project", "proj-1"),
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


def test_credentials_hidden_from_repr() -> None:
    connection = _provide(
        CONNECTION, api_key=SECRET, default_headers={"X-Api-Key": SECRET}
    )
    assert SECRET not in repr(connection)


def test_embed_requires_open_connection(sdk: MagicMock) -> None:
    connection = _provide(CONNECTION, api_key="test-key")
    with pytest.raises(RuntimeError, match=r"open\(\)"):
        connection.embed("hello", model=MODEL)
    connection.open()
    connection.close()
    with pytest.raises(RuntimeError, match=r"open\(\)"):
        connection.embed("hello", model=MODEL)
    sdk.return_value.embeddings.create.assert_not_called()


def test_setup_defaults_reach_request(sdk: MagicMock) -> None:
    setup = _open_setup()
    assert setup.model_kwargs == {"model": MODEL, "encoding_format": "float"}
    setup.embed("hello")
    sdk.return_value.embeddings.create.assert_called_once_with(
        model=MODEL,
        input="hello",
        encoding_format="float",
        dimensions=NOT_GIVEN,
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
        model=" ",
        encoding_format="base64",
        dimensions=0,
        additional_kwargs=extras,
    )
    assert dict(extras) == entries
    assert setup.model == "override-model"
    assert setup.model_kwargs == entries
    setup.embed("hello")
    sdk.return_value.embeddings.create.assert_called_once_with(
        model="override-model",
        input="hello",
        encoding_format="float",
        dimensions=MAX_INT,
        extra_body={"service_tier": "flex"},
    )


def test_yaml_setup_applies_winning_values_before_validation(sdk: MagicMock) -> None:
    document = """
embedding_model_setups:
  - name: search
    clazz: openai
    connection: conn
    dimensions: 0
    additional_kwargs:
      model: "00123"
      dimensions: "512"
      user: indexer
      custom: {k: 1}
  - name: numeric
    clazz: openai
    connection: conn
    model: 123
  - name: invalid
    clazz: openai
    connection: conn
    model: text-embedding-3-small
    dimensions: 512
    additional_kwargs: {dimensions: 0}
"""
    with patch.object(Path, "read_text", return_value=document):
        _, resources, _ = build_agents("openai.yaml")
    setups = resources[ResourceType.EMBEDDING_MODEL]
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = _open_connection()
    setup = PythonResourceProvider.get("search", setups["search"]).provide(
        context, AgentConfiguration()
    )
    setup.open()
    setup.embed("hello", user="batch")
    assert setup.model == "00123"
    sdk.return_value.embeddings.create.assert_called_once_with(
        model="00123",
        input="hello",
        encoding_format="float",
        dimensions=512,
        extra_body={"user": "batch", "custom": {"k": 1}},
    )
    with pytest.raises(ValueError, match="model"):
        PythonResourceProvider.get("numeric", setups["numeric"]).provide(
            context, AgentConfiguration()
        )
    with pytest.raises(ValueError, match="dimensions"):
        PythonResourceProvider.get("invalid", setups["invalid"]).provide(
            context, AgentConfiguration()
        )


def test_per_call_values_override_setup_for_one_request(sdk: MagicMock) -> None:
    extras = {"user": "indexer", "custom": {"a": 1, "b": 2}}
    setup = _open_setup(dimensions=8, additional_kwargs=extras)
    setup.embed(
        "hello",
        model="456",
        encoding_format="base64",
        dimensions="256",
        user="batch",
        per_call=2,
    )
    setup.embed("hello", dimensions=None, user=None, custom={"a": 3})
    setup.embed("hello")
    common = {"input": "hello", "encoding_format": "float"}
    assert [c.kwargs for c in sdk.return_value.embeddings.create.call_args_list] == [
        {
            **common,
            "model": "456",
            "encoding_format": "base64",
            "dimensions": 256,
            "extra_body": {"per_call": 2, "user": "batch", "custom": {"a": 1, "b": 2}},
        },
        {
            **common,
            "model": MODEL,
            "dimensions": NOT_GIVEN,
            "extra_body": {"custom": {"a": 3}},
        },
        {
            **common,
            "model": MODEL,
            "dimensions": 8,
            "extra_body": extras,
        },
    ]
    assert setup.model == MODEL
    assert extras == {"user": "indexer", "custom": {"a": 1, "b": 2}}


@pytest.mark.parametrize(
    ("key", "value", "message"),
    [
        ("model", 123, "model"),
        ("model", " ", "model: value must not be blank"),
        (
            "encoding_format",
            "hex",
            "encoding_format: expected one of \\[float, base64\\]",
        ),
        ("encoding_format", None, "Explicit None is not allowed"),
        ("dimensions", 0, "dimensions: value is below"),
        ("dimensions", MAX_INT + 1, "dimensions: value is above"),
        ("user", " ", "Extra inputs are not permitted"),
        ("additional_kwargs", None, "additional_kwargs: expected a mapping"),
        ("additional_kwargs", "not-a-map", "additional_kwargs: expected a mapping"),
        ("additional_kwargs", {1: 2}, "additional_kwargs: expected string keys"),
        ("additional_kwargs", {"input": "x"}, "input"),
        ("additional_kwargs", {"additional_kwargs": {}}, "additional_kwargs"),
        ("additional_kwargs", {"api_key": SECRET}, "api_key"),
        ("additional_kwargs", {"dimensions": 0}, "dimensions: value is below"),
        ("timeout", -1, "timeout"),
        ("extra_headers", {"X-Route": 1}, "extra_headers"),
        ("extra_query", {1: SECRET}, "extra_query"),
    ],
)
def test_invalid_setup_parameter_rejected(key: str, value: Any, message: str) -> None:
    with pytest.raises(ValueError, match=message) as error:
        _provide(SETUP, **{"connection": "conn", "model": MODEL, key: value})
    assert SECRET not in str(error.value)


@pytest.mark.parametrize(
    "arguments",
    [
        # Pydantic attaches every argument, including accepted ones, to the error.
        {"additional_kwargs": {"input": "x", "k": SECRET}},
        {"user": SECRET},
    ],
)
def test_setup_error_hides_values(arguments: dict[str, Any]) -> None:
    with pytest.raises(ValueError) as error:
        _provide(SETUP, **{"connection": "conn", "model": MODEL, **arguments})
    assert SECRET not in str(error.value)


INTEGER_RULE = "Expected an integer or a decimal integer string"


@pytest.mark.parametrize(
    ("clazz", "key", "value", "message"),
    [
        (CONNECTION, "max_retries", True, INTEGER_RULE),
        (CONNECTION, "max_retries", SECRET, INTEGER_RULE),
        (SETUP, "dimensions", 256.0, INTEGER_RULE),
        (SETUP, "dimensions", SECRET, INTEGER_RULE),
        (CONNECTION, "max_retries", "x\n" + SECRET, INTEGER_RULE),
        (SETUP, "dimensions", "x\n" + SECRET, INTEGER_RULE),
    ],
)
def test_integer_parse_error_keeps_rule_without_value(
    clazz: str, key: str, value: Any, message: str
) -> None:
    required = (
        {"api_key": "test-key"}
        if clazz == CONNECTION
        else {"connection": "conn", "model": MODEL}
    )
    with pytest.raises(ValueError, match=message) as error:
        _provide(clazz, **{**required, key: value})
    assert SECRET not in str(error.value)


# The per-call rules are the setup's, so a few values show that they are applied.
@pytest.mark.parametrize(
    ("key", "value", "message"),
    [
        ("model", None, "model"),
        ("model", 123, "model: expected a string"),
        ("model", " ", "model: value must not be blank"),
        ("encoding_format", None, "encoding_format: explicit null is not allowed"),
        ("dimensions", 0, "dimensions: value is below"),
        ("dimensions", MAX_INT + 1, "dimensions: value is above"),
        ("dimensions", SECRET, "dimensions: invalid value"),
        ("additional_kwargs", None, "additional_kwargs"),
        ("additional_kwargs", {}, "additional_kwargs"),
        ("additional_kwargs", {"user": SECRET}, "additional_kwargs"),
        ("input", SECRET, "input"),
        ("connection", "other", "connection"),
        ("timeout", 2_147_483.648, "timeout"),
        ("extra_headers", {"X-Route": 1}, "extra_headers"),
        ("extra_query", {1: SECRET}, "extra_query"),
        ("api_key", SECRET, "api_key"),
    ],
)
def test_invalid_per_call_value_sends_no_request(
    sdk: MagicMock, key: str, value: Any, message: str
) -> None:
    setup = _open_setup()
    with pytest.raises(ValueError, match=message) as error:
        setup.embed("hello", **{key: value})
    assert SECRET not in str(error.value)
    sdk.return_value.embeddings.create.assert_not_called()


def test_embedding_http_options_are_separate_from_body(sdk: MagicMock) -> None:
    setup = _open_setup(
        extra_headers={"X-Route": "setup"},
        extra_query={"version": "setup"},
        timeout=1,
        additional_kwargs={"timeout": 2.5, "user": "batch"},
    )
    setup.embed(
        "hello", extra_headers={"X-Route": "call"}, extra_query={"q": "call"}, timeout=0
    )
    setup.embed("hello", extra_headers=None, extra_query=None, timeout=None)
    setup.embed("hello")

    call, cleared, restored = (
        item.kwargs for item in sdk.return_value.embeddings.create.call_args_list
    )
    assert call["extra_body"] == {"user": "batch"}
    assert call["extra_headers"] == {"X-Route": "call"}
    assert call["extra_query"] == {"q": "call"}
    assert call["timeout"] is None
    assert {"extra_headers", "extra_query", "timeout"}.isdisjoint(cleared)
    assert restored["extra_headers"] == {"X-Route": "setup"}
    assert restored["extra_query"] == {"version": "setup"}
    assert restored["timeout"] == 2.5


def test_per_call_mapping_proxy_accepted(sdk: MagicMock) -> None:
    setup = _open_setup()
    setup.embed("hello", **MappingProxyType({"user": "u", "dimensions": 3}))
    sdk.return_value.embeddings.create.assert_called_once_with(
        model=MODEL,
        input="hello",
        encoding_format="float",
        dimensions=3,
        extra_body={"user": "u"},
    )


def _open_connection() -> Resource:
    connection = _provide(CONNECTION, api_key="test-key")
    connection.open()
    return connection


@pytest.mark.parametrize(
    ("arguments", "sent"),
    [
        # The dimensions range is left to OpenAI.
        ({"model": MODEL, "dimensions": 0}, {"model": MODEL, "dimensions": 0}),
        (
            {"model": MODEL, "encoding_format": None},
            {"model": MODEL, "dimensions": NOT_GIVEN},
        ),
        (
            {
                "model": MODEL,
                "dimensions": 4,
                "user": "u",
                "input_type": "query",
                "omit": None,
            },
            {
                "model": MODEL,
                "dimensions": 4,
                "extra_body": {"user": "u", "input_type": "query"},
            },
        ),
    ],
    ids=["zero-dimensions", "null-format", "flat-extras"],
)
def test_direct_connection_call_builds_request(
    sdk: MagicMock, arguments: dict[str, Any], sent: dict[str, Any]
) -> None:
    _open_connection().embed("hello", **arguments)
    sdk.return_value.embeddings.create.assert_called_once_with(
        **{"input": "hello", "encoding_format": "float", "extra_body": None, **sent}
    )


@pytest.mark.parametrize(
    ("arguments", "message"),
    [
        ({"model": MODEL, "input": SECRET}, "input"),
        ({"model": MODEL, "api_key": SECRET}, "api_key"),
        ({"model": MODEL, "default_headers": {"X-Key": SECRET}}, "default_headers"),
        ({"model": MODEL, "default_query": {"route": SECRET}}, "default_query"),
    ],
)
def test_invalid_direct_call_sends_no_request(
    sdk: MagicMock, arguments: dict[str, Any], message: str
) -> None:
    with pytest.raises(ValueError, match=message) as error:
        _open_connection().embed("hello", **arguments)
    assert SECRET not in str(error.value)
    sdk.return_value.embeddings.create.assert_not_called()


def test_empty_batch_still_validates_parameters(sdk: MagicMock) -> None:
    setup = _open_setup()
    with pytest.raises(ValueError, match="dimensions"):
        setup.embed([], dimensions=0)
    with pytest.raises(ValueError, match="input"):
        _open_connection().embed([], model=MODEL, input="x")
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
