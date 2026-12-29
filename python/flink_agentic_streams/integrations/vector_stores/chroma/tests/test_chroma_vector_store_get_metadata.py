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
comes back as a ``None`` entry. Reading such a document must not fail, and an
untagged document must read back with empty metadata.

The tests below run against an in-memory ChromaDB, so they assert against the
response shape Chroma really returns. Neither an external service nor an
embedding model is needed: the documents are written straight through the
Chroma collection and read back through the vector store.
"""

import pytest

chromadb = pytest.importorskip("chromadb")

from flink_agentic_streams.integrations.vector_stores.chroma.chroma_vector_store import (  # noqa: E402
    ChromaVectorStore,
)

COLLECTION = "chroma_optional_metadata_tests"


@pytest.fixture(scope="module")
def metadata_store() -> ChromaVectorStore:
    """A store holding one untagged and one tagged document."""
    store = ChromaVectorStore(
        embedding_model=None,
        collection=COLLECTION,
    )
    store.open()
    store.create_collection_if_not_exists(name=COLLECTION)
    collection = store.client.get_or_create_collection(name=COLLECTION)
    # Chroma expects one metadata entry per id in a single call, so the tagged
    # and the untagged document are written separately.
    collection.add(ids=["plain"], documents=["alpha"], embeddings=[[1.0, 0.0]])
    collection.add(
        ids=["tagged"],
        documents=["beta"],
        embeddings=[[0.0, 1.0]],
        metadatas=[{"kind": "note"}],
    )
    return store


def test_get_returns_untagged_document_with_empty_metadata(
    metadata_store: ChromaVectorStore,
) -> None:
    """A document stored without metadata reads back with empty metadata."""
    got = metadata_store.get(ids=["plain"], collection_name=COLLECTION)

    assert len(got) == 1
    assert got[0].id == "plain"
    assert got[0].content == "alpha"
    assert got[0].metadata == {}


def test_get_keeps_metadata_of_tagged_document(
    metadata_store: ChromaVectorStore,
) -> None:
    """A document stored with metadata keeps it untouched."""
    got = metadata_store.get(ids=["tagged"], collection_name=COLLECTION)

    assert len(got) == 1
    assert got[0].id == "tagged"
    assert got[0].content == "beta"
    assert got[0].metadata == {"kind": "note"}


def test_get_mixed_read_returns_both_documents(
    metadata_store: ChromaVectorStore,
) -> None:
    """One untagged document must not fail the whole batch."""
    got = metadata_store.get(ids=["plain", "tagged"], collection_name=COLLECTION)

    by_id = {document.id: document for document in got}
    assert set(by_id) == {"plain", "tagged"}
    assert by_id["plain"].metadata == {}
    assert by_id["tagged"].metadata == {"kind": "note"}


def test_get_returns_no_documents_for_empty_result(
    metadata_store: ChromaVectorStore,
) -> None:
    """An empty result stays empty."""
    assert metadata_store.get(ids=["missing"], collection_name=COLLECTION) == []
