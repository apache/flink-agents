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
from unittest.mock import MagicMock

import pytest

from flink_agentic_streams.api.chat_message import ImageBlock, TextBlock
from flink_agentic_streams.plan.resource.java.java_embedding_model import (
    JavaEmbeddingModelConnection,
    JavaEmbeddingModelSetup,
)


class _JavaTokenUsage:
    def getPromptTokens(self) -> int:
        return 7

    def getTotalTokens(self) -> int:
        return 9


class _JavaEmbeddingResult:
    def getEmbeddings(self) -> list[list[float]]:
        return [[0.1, 0.2], [0.3, 0.4]]

    def getTokenUsage(self) -> _JavaTokenUsage:
        return _JavaTokenUsage()


@pytest.mark.parametrize(
    ("wrapper_class", "kwargs"),
    [
        (JavaEmbeddingModelConnection, {}),
        (
            JavaEmbeddingModelSetup,
            {"connection": "connection", "model": "test-model"},
        ),
    ],
)
def test_java_embedding_wrappers_preserve_usage(
    wrapper_class: type[JavaEmbeddingModelConnection | JavaEmbeddingModelSetup],
    kwargs: dict[str, str],
) -> None:
    j_resource = MagicMock()
    j_resource.getModel.return_value = "test-model"
    j_resource.embed.return_value = _JavaEmbeddingResult()
    adapter = MagicMock()
    adapter.fromPythonDataContentBlock.side_effect = lambda block: block
    adapter.fromPythonDataContentBlocks.side_effect = lambda blocks: blocks
    wrapper = wrapper_class(j_resource, adapter, **kwargs)

    result = wrapper.embed(["first", "second"], batch_size=2)

    assert result.embeddings == [[0.1, 0.2], [0.3, 0.4]]
    assert result.token_usage is not None
    assert result.token_usage.prompt_tokens == 7
    assert result.token_usage.total_tokens == 9
    j_resource.embed.assert_called_once_with(
        [TextBlock(text=t).model_dump(mode="json") for t in ["first", "second"]],
        {"batch_size": 2},
    )


@pytest.mark.parametrize(
    ("model_options", "resolved_model"),
    [
        ({}, "nomic-embed-text"),
        ({"model": None}, "nomic-embed-text"),
        ({"model": "custom-model"}, "custom-model"),
    ],
)
def test_java_embedding_setup_uses_resolved_model(
    model_options: dict, resolved_model: str
) -> None:
    """The wrapper exposes the actual model resolved by the Java setup."""
    j_resource = MagicMock()
    j_resource.getModel.return_value = resolved_model
    setup = JavaEmbeddingModelSetup(
        j_resource, MagicMock(), connection="connection", **model_options
    )

    assert setup.connection == "connection"
    assert setup.model == resolved_model


def test_java_embedding_setup_preserves_block_order_and_result_shape() -> None:
    """Mixed batches keep one vector per input and a single block returns one vector."""
    j_resource = MagicMock()
    j_resource.getModel.return_value = "test-model"
    adapter = MagicMock()
    adapter.fromPythonDataContentBlock.side_effect = lambda block: block
    adapter.fromPythonDataContentBlocks.side_effect = lambda blocks: blocks
    setup = JavaEmbeddingModelSetup(
        j_resource, adapter, connection="connection", model="test-model"
    )
    image = ImageBlock.from_base64("image/png", "aGk=")
    j_resource.embed.return_value = _JavaEmbeddingResult()

    result = setup.embed(["caption", image], dimension=2)

    assert result.embeddings == [[0.1, 0.2], [0.3, 0.4]]
    assert result.token_usage is not None
    assert result.token_usage.total_tokens == 9
    j_resource.embed.assert_called_once_with(
        [
            TextBlock(text="caption").model_dump(mode="json"),
            image.model_dump(mode="json"),
        ],
        {"dimension": 2},
    )

    adapter.fromPythonDataContentBlocks.assert_called_once()
    adapter.fromPythonDataContentBlock.assert_not_called()
    j_resource.embed.reset_mock()
    single_result = MagicMock()
    single_result.getEmbeddings.return_value = [0.1, 0.2]
    single_result.getTokenUsage.return_value = None
    j_resource.embed.return_value = single_result
    result = setup.embed(image)
    assert result.embeddings == [0.1, 0.2]
    assert result.token_usage is None
    j_resource.embed.assert_called_once_with(image.model_dump(mode="json"), {})


@pytest.mark.parametrize("size", [0, 1, 128])
@pytest.mark.parametrize(
    "wrapper_class", [JavaEmbeddingModelConnection, JavaEmbeddingModelSetup]
)
def test_batch_conversion_uses_one_adapter_call(size: int, wrapper_class: type) -> None:
    """Batch conversion crosses the language boundary once regardless of input size."""
    resource = MagicMock()
    resource.getModel.return_value = "fixture"
    vectors = [[float(i)] for i in range(size)]
    resource.embed.return_value.getEmbeddings.return_value = vectors
    resource.embed.return_value.getTokenUsage.return_value = None
    adapter = MagicMock()
    java_blocks = object()
    adapter.fromPythonDataContentBlocks.return_value = java_blocks
    wrapper = wrapper_class(resource, adapter, connection="connection", model="fixture")
    content = [str(i) for i in range(size)]

    result = wrapper.embed(content)

    adapter.fromPythonDataContentBlocks.assert_called_once_with(
        [TextBlock(text=item).model_dump(mode="json") for item in content]
    )
    adapter.fromPythonDataContentBlock.assert_not_called()
    resource.embed.assert_called_once_with(java_blocks, {})
    assert result.embeddings == vectors
    assert result.token_usage is None
