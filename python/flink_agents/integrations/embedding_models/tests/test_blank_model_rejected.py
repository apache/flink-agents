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
"""Embedding model setups fail on a blank model instead of sending it.

Each setup is built with only a connection name and the model, so no service
is contacted.
"""

from typing import Dict, Type

import pytest

from flink_agents.api.embedding_models.embedding_model import BaseEmbeddingModelSetup
from flink_agents.integrations.embedding_models import dashscope_embedding_model
from flink_agents.integrations.embedding_models.local.ollama_embedding_model import (
    OllamaEmbeddingModelSetup,
)
from flink_agents.integrations.embedding_models.openai_embedding_model import (
    OpenAIEmbeddingModelSetup,
)

SETUPS: Dict[str, Type[BaseEmbeddingModelSetup]] = {
    "OpenAI": OpenAIEmbeddingModelSetup,
    "Ollama": OllamaEmbeddingModelSetup,
    "DashScope": dashscope_embedding_model.DashScopeEmbeddingModelSetup,
}


@pytest.mark.parametrize("provider", list(SETUPS))
@pytest.mark.parametrize("model", ["", "   "])
def test_blank_model_rejected(provider: str, model: str) -> None:
    """A blank model raises when the setup is created."""
    with pytest.raises(
        ValueError, match="Embedding model setup model must not be blank."
    ):
        SETUPS[provider](connection="conn", model=model)


def test_omitted_dashscope_model_uses_the_default() -> None:
    """An omitted model still resolves to the DashScope setup's default."""
    setup = dashscope_embedding_model.DashScopeEmbeddingModelSetup(connection="conn")

    assert setup.model == dashscope_embedding_model.DEFAULT_MODEL
