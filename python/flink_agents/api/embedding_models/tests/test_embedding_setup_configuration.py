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

from typing import Any, ClassVar

import pytest

from flink_agents.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetupConfiguration,
)
from flink_agents.api.resource_option import ResourceOption


class _ProviderSetupConfiguration(BaseEmbeddingModelSetupConfiguration):
    RESOURCE_NAME: ClassVar[str] = "test.ProviderSetup"

    DIMENSIONS: ClassVar[ResourceOption[int]] = ResourceOption("dimensions", int)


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
