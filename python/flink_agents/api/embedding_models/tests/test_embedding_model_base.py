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

from flink_agents.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
    BaseEmbeddingModelSetup,
)


class _MinimalEmbeddingModelSetup(BaseEmbeddingModelSetup):
    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return self.model_dump(exclude={"connection"}, exclude_none=True)


def test_custom_projection_does_not_gain_setup_only_fields() -> None:
    connection = MagicMock(spec=BaseEmbeddingModelConnection)
    setup = _MinimalEmbeddingModelSetup(connection=connection, model="model")
    setup.embed("query")
    connection.embed.assert_called_once_with("query", model="model")


@pytest.mark.parametrize("model", ["", "   "])
def test_blank_model_raises_value_error(model: str) -> None:
    """A blank `model` is rejected when the setup is created."""
    with pytest.raises(
        ValueError, match="Embedding model setup model must not be blank."
    ):
        _MinimalEmbeddingModelSetup(connection="c", model=model)
