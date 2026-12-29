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
"""Embedding setup defaults and model validation without live provider calls."""

from typing import Dict, Type
from unittest.mock import MagicMock, PropertyMock, patch

import pytest

from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetup,
)
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.integrations.embedding_models import (
    dashscope_embedding_model,
)
from flink_agentic_streams.integrations.embedding_models.local.ollama_embedding_model import (
    OllamaEmbeddingModelConnection,
    OllamaEmbeddingModelSetup,
)
from flink_agentic_streams.integrations.embedding_models.openai_embedding_model import (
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
    with pytest.raises(ValueError, match="model.*must not be blank"):
        SETUPS[provider](connection="conn", model=model)


@pytest.mark.parametrize("model_options", [{}, {"model": None}])
@pytest.mark.parametrize(
    ("setup_class", "options", "expected"),
    [
        (OllamaEmbeddingModelSetup, {}, "nomic-embed-text"),
        (
            dashscope_embedding_model.DashScopeEmbeddingModelSetup,
            {},
            "text-embedding-v4",
        ),
        (
            dashscope_embedding_model.DashScopeEmbeddingModelSetup,
            {"api_type": "multimodal"},
            "qwen3-vl-embedding",
        ),
    ],
)
def test_setup_resolves_omitted_and_null_models(
    setup_class, options: dict, expected: str, model_options: dict
) -> None:
    """Defaults are visible on the setup and in its outgoing parameters."""
    setup = setup_class(connection="conn", **options, **model_options)
    assert setup.model == expected
    assert setup.model_kwargs["model"] == expected


@pytest.mark.parametrize("provider", list(SETUPS))
def test_explicit_model_is_preserved(provider: str) -> None:
    """Do not trim or replace a user-selected model."""
    setup = SETUPS[provider](connection="conn", model=" custom-model ")
    assert setup.model == " custom-model "
    assert setup.model_kwargs["model"] == setup.model


@pytest.mark.parametrize("model_options", [{}, {"model": None}])
def test_openai_has_no_default_model(model_options: dict) -> None:
    """OpenAI requires a model, including when using a compatible endpoint."""
    with pytest.raises((TypeError, ValueError), match="model"):
        OpenAIEmbeddingModelSetup(connection="conn", **model_options)


@pytest.mark.parametrize(
    "model_options", [{}, {"model": None}, {"model": " custom-model "}]
)
def test_ollama_setup_model_reaches_client(model_options: dict) -> None:
    """Exercise setup resolution and the production connection without a server."""
    connection = OllamaEmbeddingModelConnection(host="http://localhost:11434")
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = OllamaEmbeddingModelSetup(
        connection="conn", resource_context=context, **model_options
    )
    setup.open()
    with patch.object(
        OllamaEmbeddingModelConnection, "client", new_callable=PropertyMock
    ) as client:
        client.return_value.embed.return_value = MagicMock(
            embeddings=[[0.1]], prompt_eval_count=1
        )
        setup.embed("first")
        assert client.return_value.embed.call_args.kwargs["model"] == setup.model
        setup.embed("second", model="override-model")
        assert client.return_value.embed.call_args.kwargs["model"] == "override-model"
        assert setup.model == (model_options.get("model") or "nomic-embed-text")


@pytest.mark.parametrize(
    ("model_options", "setup_error"),
    [
        ({}, None),
        ({"model": None}, "model: explicit null is not allowed"),
        ({"model": ""}, "model: value must not be blank"),
        ({"model": "   "}, "model: value must not be blank"),
        ({"model": 42}, "model: expected a string"),
    ],
)
def test_ollama_requires_valid_model_before_client_access(
    model_options: dict, setup_error: str | None
) -> None:
    """Both direct requests and invalid overrides fail before creating a client."""
    connection = OllamaEmbeddingModelConnection(host="http://localhost:11434")
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    setup = OllamaEmbeddingModelSetup(connection="conn", resource_context=context)
    setup.open()
    with patch.object(
        OllamaEmbeddingModelConnection, "client", new_callable=PropertyMock
    ) as client:
        with pytest.raises(ValueError, match="non-blank 'model'"):
            connection.embed("first", **model_options)
        if setup_error:
            with pytest.raises(ValueError, match=setup_error):
                setup.embed("first", **model_options)
        client.assert_not_called()
