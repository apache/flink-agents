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
"""Reading Chroma documents that were stored without metadata.

Chroma treats metadata as optional: a document stored without any metadata
comes back as a ``None`` entry, and the whole ``metadatas`` key is missing
when no document in the result carries metadata. Reading such a document
must not fail, and an untagged document must read back with empty metadata.

The Chroma client is stubbed here, so these tests pin how the adapter reads
the response shapes Chroma produces without starting an embedded Chroma
server. The round trip against a real in-memory ChromaDB is covered by
``test_chroma_vector_store.py``.
"""

from typing import Any, Dict

import chromadb
import pytest

from flink_agents.integrations.vector_stores.chroma.chroma_vector_store import (
    ChromaVectorStore,
)


class _StubCollection:
    """A Chroma collection that returns one recorded ``get()`` response."""

    def __init__(self, response: Dict[str, Any]) -> None:
        self._response = response

    def get(self, **kwargs: Any) -> Dict[str, Any]:
        return self._response


class _StubClient:
    """A Chroma client handing out one stubbed collection."""

    def __init__(self, response: Dict[str, Any]) -> None:
        self._response = response

    def get_collection(self, name: str) -> _StubCollection:
        return _StubCollection(self._response)


def _store_returning(
    monkeypatch: pytest.MonkeyPatch, response: Dict[str, Any]
) -> ChromaVectorStore:
    """Build a store whose Chroma client returns the given ``get()`` response."""
    client = _StubClient(response)
    monkeypatch.setattr(chromadb, "EphemeralClient", lambda *args, **kwargs: client)
    return ChromaVectorStore(
        name="chroma_vector_store",
        embedding_model=None,
        collection="stubbed",
    )


def test_get_returns_untagged_document_with_empty_metadata(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A document stored without metadata reads back with empty metadata."""
    store = _store_returning(
        monkeypatch,
        {"ids": ["plain"], "documents": ["alpha"], "metadatas": [None]},
    )

    got = store.get(ids=["plain"])

    assert len(got) == 1
    assert got[0].id == "plain"
    assert got[0].content == "alpha"
    assert got[0].metadata == {}


def test_get_keeps_metadata_of_tagged_document(monkeypatch: pytest.MonkeyPatch) -> None:
    """A document stored with metadata keeps it untouched."""
    store = _store_returning(
        monkeypatch,
        {
            "ids": ["tagged"],
            "documents": ["beta"],
            "metadatas": [{"kind": "note"}],
        },
    )

    got = store.get(ids=["tagged"])

    assert len(got) == 1
    assert got[0].id == "tagged"
    assert got[0].metadata == {"kind": "note"}


def test_get_mixed_read_returns_both_documents(monkeypatch: pytest.MonkeyPatch) -> None:
    """One untagged document must not fail the whole batch."""
    store = _store_returning(
        monkeypatch,
        {
            "ids": ["plain", "tagged"],
            "documents": ["alpha", "beta"],
            "metadatas": [None, {"kind": "note"}],
        },
    )

    got = store.get(ids=["plain", "tagged"])

    assert [d.id for d in got] == ["plain", "tagged"]
    assert got[0].metadata == {}
    assert got[1].metadata == {"kind": "note"}


def test_get_without_metadatas_key_returns_empty_metadata(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A response that carries no metadata at all reads back empty."""
    store = _store_returning(
        monkeypatch,
        {"ids": ["plain"], "documents": ["alpha"]},
    )

    got = store.get(ids=["plain"])

    assert len(got) == 1
    assert got[0].metadata == {}


def test_get_returns_no_documents_for_empty_result(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """An empty result stays empty."""
    store = _store_returning(
        monkeypatch,
        {"ids": [], "documents": [], "metadatas": []},
    )

    assert store.get(ids=["missing"]) == []
