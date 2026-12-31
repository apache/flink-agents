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
from typing import Any, Dict
from unittest.mock import MagicMock

import pytest

from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
    BaseEmbeddingModelSetup,
)
from flink_agentic_streams.api.tests.model_configurations import (
    EmbeddingSetupConfiguration,
)


class _MinimalEmbeddingModelSetup(BaseEmbeddingModelSetup):
    _setup_configuration = EmbeddingSetupConfiguration

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return {"model": self.model}


@pytest.mark.parametrize("model", ["", "   "])
def test_blank_model_raises_value_error(model: str) -> None:
    """A blank `model` is rejected when the setup is created."""
    with pytest.raises(ValueError, match="model: value must not be blank"):
        _MinimalEmbeddingModelSetup(connection="c", model=model)


def test_embedding_setup_requires_configuration() -> None:
    class MissingConfiguration(BaseEmbeddingModelSetup):
        pass

    with pytest.raises(TypeError, match="_setup_configuration"):
        MissingConfiguration(connection="c", model="m")


def test_custom_setup_validates_embedding_overrides() -> None:
    setup = _MinimalEmbeddingModelSetup(connection="c", model="m")
    connection = MagicMock(spec=BaseEmbeddingModelConnection)
    setup.connection = connection

    with pytest.raises(ValueError, match="additional_kwargs"):
        setup.embed("text", additional_kwargs={"dimensions": 256})
    with pytest.raises(ValueError, match="input"):
        setup.embed("text", input="other")
    connection.embed.assert_not_called()

    setup.embed("text", dimensions=256)
    connection.embed.assert_called_once_with("text", model="m", dimensions=256)
