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
"""Batch embedding for vector store writes."""

from __future__ import annotations

from typing import Any
from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetup,
    EmbeddingResult,
)
from flink_agentic_streams.api.vector_stores.vector_store import (
    BaseVectorStore,
    BaseVectorStoreConfiguration,
    Document,
)


class _Store(BaseVectorStore):
    _store_configuration = BaseVectorStoreConfiguration
    written: list[Document] | None = None

    @property
    def store_kwargs(self) -> dict[str, Any]:
        return {}

    def _add_embedding(self, documents: list[Document], **kwargs: Any) -> list[str]:
        self.written = documents
        return [doc.id for doc in documents if doc.id is not None]

    def _update_embedding(self, documents: list[Document], **kwargs: Any) -> None:
        self.written = documents

    def get(self, *args: Any, **kwargs: Any) -> list[Document]:
        raise NotImplementedError

    def delete(self, *args: Any, **kwargs: Any) -> None:
        raise NotImplementedError

    def _query_embedding(self, *args: Any, **kwargs: Any) -> list[Document]:
        raise NotImplementedError


def test_store_requires_configuration(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delattr(_Store, "_store_configuration")
    with pytest.raises(TypeError, match="_store_configuration"):
        _Store()


@pytest.mark.parametrize("operation", ["add", "update"])
def test_batch_embeds_only_missing_vectors_in_order(operation: str) -> None:
    model = Mock(spec=BaseEmbeddingModelSetup)
    model.embed.return_value = EmbeddingResult([[1.0], [3.0]])
    store = _Store(embedding_model=model)
    store.open()
    documents = [
        Document(content="first", id="1"),
        Document(content="second", id="2", embedding=[2.0]),
        Document(content="third", id="3"),
    ]

    getattr(store, operation)(documents)

    model.embed.assert_called_once_with(["first", "third"])
    assert store.written == documents
    assert [doc.embedding for doc in documents] == [[1.0], [2.0], [3.0]]


def test_precomputed_vectors_need_no_model() -> None:
    store = _Store()
    doc = Document(id="1", content="first", embedding=[1.0])
    store.add(doc)
    assert store.written == [doc]


@pytest.mark.parametrize("vectors", [[[1.0]], [1.0, 2.0], [[1.0], []]])
def test_invalid_batch_fails_before_modifying_or_writing_documents(vectors) -> None:
    model = Mock(spec=BaseEmbeddingModelSetup)
    model.embed.return_value = EmbeddingResult(vectors)
    store = _Store(embedding_model=model)
    documents = [Document(content="first"), Document(content="second")]

    with pytest.raises(ValueError, match="Expected"):
        store.add(documents)

    assert all(doc.embedding is None for doc in documents)
    assert store.written is None
