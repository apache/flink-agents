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
"""Contract tests for the shared embedding model setup configuration."""

from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from typing import Any, ClassVar
from unittest.mock import MagicMock, call

import pytest

from flink_agents.api.configuration import NonBlank, NumericRange
from flink_agents.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
    BaseEmbeddingModelSetup,
    BaseEmbeddingModelSetupConfiguration,
)
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.resource_option import ResourceOption


class _ProviderSetupConfiguration(BaseEmbeddingModelSetupConfiguration):
    RESOURCE_NAME: ClassVar[str] = "test.ProviderSetup"

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model", str, "default", constraint=NonBlank()
    )
    DIMENSIONS: ClassVar[ResourceOption[int]] = ResourceOption(
        "dimensions", int, constraint=NumericRange.at_least(1)
    )
    OPTIONS = ("model", "dimensions")


class _ProviderSetup(BaseEmbeddingModelSetup):
    _setup_configuration = _ProviderSetupConfiguration
    dimensions: int | None = None


@pytest.mark.parametrize("extras", [{"model": "replacement"}, {}, None])
def test_legacy_configuration_rejects_explicit_extras(extras: Any) -> None:
    class LegacyConfiguration(BaseEmbeddingModelSetupConfiguration):
        MODEL = _ProviderSetupConfiguration.MODEL

    class LegacySetup(BaseEmbeddingModelSetup):
        _setup_configuration = LegacyConfiguration

        @property
        def model_kwargs(self) -> dict[str, Any]:
            return {"model": self.model}

    assert LegacySetup(connection="conn").model_kwargs == {"model": "default"}
    with pytest.raises(ValueError, match="additional_kwargs"):
        LegacySetup(connection="conn", model="original", additional_kwargs=extras)


@pytest.mark.parametrize(
    "key",
    [
        "connection",
        "additional_kwargs",
        "resource_context",
        "self",
        "input",
        "content",
        "dimensons",
    ],
)
def test_rejects_invalid_request_options_at_initialization(key: str) -> None:
    class InvalidConfiguration(_ProviderSetupConfiguration):
        OPTIONS = ("model", key)

    with pytest.raises(ValueError, match=key):
        InvalidConfiguration.from_arguments({"connection": "conn"})


def test_request_option_must_have_a_setup_field() -> None:
    class IncompleteSetup(BaseEmbeddingModelSetup):
        _setup_configuration = _ProviderSetupConfiguration

    with pytest.raises(ValueError, match="dimensions"):
        IncompleteSetup(connection="conn")


@pytest.mark.parametrize(
    "arguments",
    [{"model": 123}, {"model": " ", "additional_kwargs": {"model": 123}}],
)
def test_converts_declared_model_at_setup_and_per_call(
    arguments: dict[str, Any],
) -> None:
    setup = _ProviderSetup(connection="conn", **arguments)
    assert setup.model == "123"
    connection = MagicMock(spec=BaseEmbeddingModelConnection)
    setup.connection = connection
    setup.embed("first", model=456)
    setup.embed("next")
    assert connection.embed.call_args_list == [
        call("first", model="456"),
        call("next", model="123"),
    ]


def test_flat_parameters_are_converted_and_isolated_per_call() -> None:
    context = MagicMock(spec=ResourceContext)
    connection = MagicMock(spec=BaseEmbeddingModelConnection)
    context.get_resource.return_value = connection
    extras = {"dimensions": "512", "options": {"a": 1, "b": 2}, "user": "u"}
    setup = _ProviderSetup(
        resource_context=context,
        connection="conn",
        model=None,
        dimensions=-1,
        additional_kwargs=extras,
    )
    setup.open()
    defaults = {**extras, "model": "default", "dimensions": 512}
    assert setup.model_kwargs == defaults
    setup.model_kwargs.clear()
    setup.embed("a", dimensions="256", options={"a": 3})
    setup.embed("b", dimensions=None)
    setup.embed("c")
    assert connection.embed.call_args_list == [
        call("a", model="default", dimensions=256, options={"a": 3}, user="u"),
        call("b", **{**defaults, "dimensions": None}),
        call("c", **defaults),
    ]
    assert extras["dimensions"] == "512"
    assert setup.model_kwargs == defaults


def test_overlapping_calls_leave_setup_unchanged() -> None:
    setup = _ProviderSetup(connection="conn", dimensions=1024)
    connection = MagicMock(spec=BaseEmbeddingModelConnection)
    setup.connection = connection
    both_calls = Barrier(2, timeout=10)

    def check_request(content: str, **parameters: Any) -> None:
        both_calls.wait()
        assert parameters["dimensions"] == int(content)
        assert setup.model_kwargs["dimensions"] == 1024

    connection.embed.side_effect = check_request
    with ThreadPoolExecutor(max_workers=2) as executor:
        futures = [
            executor.submit(setup.embed, str(size), dimensions=size)
            for size in (256, 512)
        ]
        for future in futures:
            future.result()


@pytest.mark.parametrize(
    "overrides",
    [
        {"dimensions": 0},
        {"model": " "},
        {"input": "replacement"},
        {"connection": "other"},
        {"additional_kwargs": None},
        {"additional_kwargs": {}},
        {"additional_kwargs": {"dimensions": 256}},
    ],
)
def test_rejects_invalid_setup_extras_and_flat_overrides(overrides: dict) -> None:
    key = next(iter(overrides))
    with pytest.raises(ValueError, match=key):
        _ProviderSetup(connection="conn", dimensions=512, additional_kwargs=overrides)

    setup = _ProviderSetup(connection="conn")
    connection = MagicMock(spec=BaseEmbeddingModelConnection)
    setup.connection = connection
    with pytest.raises(ValueError, match=key):
        setup.embed([], **overrides)
    connection.embed.assert_not_called()


def test_null_model_selects_default_only_at_setup() -> None:
    setup = _ProviderSetup(
        connection="conn", model="other", additional_kwargs={"model": None}
    )
    assert setup.model == "default"
    with pytest.raises(ValueError, match="model"):
        setup.embed("query", model=None)


@pytest.mark.parametrize("key", ["input", "content", "self"])
def test_invalid_request_key_does_not_print_other_setup_extras(key: str) -> None:
    with pytest.raises(ValueError, match=key) as raised:
        _ProviderSetup(
            connection="c",
            additional_kwargs={key: None, "api_key": "private-value"},
        )
    assert "private-value" not in str(raised.value)


def test_common_options_parse() -> None:
    config = BaseEmbeddingModelSetupConfiguration.from_arguments({"connection": "conn"})
    assert config.get(BaseEmbeddingModelSetupConfiguration.CONNECTION) == "conn"


def test_shared_configuration_does_not_declare_model() -> None:
    # Providers declare model with their own default and requiredness.
    with pytest.raises(ValueError, match="model"):
        BaseEmbeddingModelSetupConfiguration.from_arguments(
            {"connection": "conn", "model": "m"}
        )


@pytest.mark.parametrize(
    ("arguments", "message"),
    [
        ({}, "connection"),
        ({"connection": None}, "connection"),
        ({"connection": 3}, "^connection: expected a string$"),
        ({"connection": " "}, "^Embedding model setup connection must not be blank.$"),
        ({"connection": "conn", "unknown": 1}, "unknown"),
    ],
)
def test_invalid_common_arguments_rejected(
    arguments: dict[str, Any], message: str
) -> None:
    with pytest.raises(ValueError, match=message):
        BaseEmbeddingModelSetupConfiguration.from_arguments(arguments)


def test_provider_configuration_inherits_common_options() -> None:
    config = _ProviderSetupConfiguration.from_arguments(
        {"connection": "conn", "dimensions": "256"}
    )
    assert config.get(_ProviderSetupConfiguration.CONNECTION) == "conn"
    assert config.get(_ProviderSetupConfiguration.DIMENSIONS) == 256
    with pytest.raises(ValueError, match="connection: expected a string"):
        _ProviderSetupConfiguration.from_arguments({"connection": 1})
