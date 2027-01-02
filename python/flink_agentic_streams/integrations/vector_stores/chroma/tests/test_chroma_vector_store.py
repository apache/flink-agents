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
################################################################################
import os
import time
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier, Lock
from typing import Any, Dict, List
from unittest.mock import MagicMock, Mock, patch

import pytest

chromadb = pytest.importorskip("chromadb")
from chromadb.config import Settings  # noqa: E402
from chromadb.errors import NotFoundError  # noqa: E402

from flink_agentic_streams.api.embedding_models.embedding_model import (  # noqa: E402
    BaseEmbeddingModelSetup,
    EmbeddingContent,
    EmbeddingResult,
    _text_embedding_input,
)
from flink_agentic_streams.api.resource import (  # noqa: E402
    Resource,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_context import ResourceContext  # noqa: E402
from flink_agentic_streams.api.stability import Experimental  # noqa: E402
from flink_agentic_streams.api.tests.model_configurations import (  # noqa: E402
    EmbeddingSetupConfiguration,
)
from flink_agentic_streams.api.vector_stores.vector_store import (  # noqa: E402
    Document,
    VectorStoreQuery,
)
from flink_agentic_streams.integrations.vector_stores.chroma.chroma_vector_store import (  # noqa: E402
    DEFAULT_COLLECTION,
    ChromaVectorStore,
    ChromaVectorStoreConfiguration,
    _translate_filters_to_chroma_where,
)

api_key = os.environ.get("TEST_API_KEY")
tenant = os.environ.get("TEST_TENANT")
database = os.environ.get("TEST_DATABASE")


# ---------------------------------------------------------------------------
# Configuration, defaults, validation, and client forwarding unit tests
# ---------------------------------------------------------------------------
def test_chroma_defaults() -> None:
    store = ChromaVectorStore()
    other = ChromaVectorStore()
    assert store.embedding_model is None
    assert store.persist_directory is None
    assert store.host is None
    assert store.port == 8000
    assert store.api_key is None
    assert store.client_settings is None
    assert store.tenant == "default_tenant"
    assert store.database == "default_database"
    assert store.default_collection == DEFAULT_COLLECTION
    assert store.collection_metadata == {}
    assert store.collection_metadata is not other.collection_metadata
    assert store.auto_create_collection is True
    assert store.store_kwargs == {
        "auto_create_collection": True,
        "collection_metadata": {},
    }


def test_chroma_collection_overrides_stay_local() -> None:
    store = ChromaVectorStore(
        collection="docs",
        collection_metadata={"source": "default"},
        embedding_model=MockEmbeddingModel(connection="mock", model="mock"),
    )
    doc = Document(content="text", embedding=[1.0])
    with patch.object(chromadb, "EphemeralClient") as factory:
        client = factory.return_value
        client.get_max_batch_size.return_value = 1
        store.add(doc, collection_name="existing", auto_create_collection="false")
        client.get_collection.assert_called_once_with(name="existing")
        client.get_or_create_collection.assert_not_called()

        where = {"category": "book"}
        query = VectorStoreQuery(
            query_text="text",
            extra_args={"auto_create_collection": "FALSE", "where": where},
        )
        collection = client.get_collection.return_value
        collection.query.return_value = {"documents": [[]]}
        store.query(query)
        client.get_collection.assert_called_with(name="docs")
        assert collection.query.call_args.kwargs["where"] == where

        store.add(doc, collection_metadata={"rank": 1})
        client.get_or_create_collection.assert_called_once_with(
            name="docs", metadata={"rank": 1}
        )
        store.add(doc)
        client.get_or_create_collection.assert_called_with(
            name="docs", metadata={"source": "default"}
        )


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("auto_create_collection", "no"),
        ("auto_create_collection", None),
        ("collection_metadata", []),
        ("collection_metadata", None),
    ],
)
def test_chroma_rejects_invalid_collection_overrides(key: str, value: Any) -> None:
    store = ChromaVectorStore()
    with patch.object(chromadb, "EphemeralClient") as factory:
        with pytest.raises(ValueError, match=key):
            store.add(Document(content="text", embedding=[1.0]), **{key: value})
        factory.assert_not_called()


def test_chroma_configuration_metadata() -> None:
    assert (
        ChromaVectorStoreConfiguration.RESOURCE_NAME
        == ResourceName.VectorStore.CHROMA_VECTOR_STORE
    )
    assert vars(ChromaVectorStoreConfiguration)[
        "__flink_agents_stability__"
    ] == Experimental(since="1.0.0")


def test_chroma_resolves_only_named_embedding_models() -> None:
    context = Mock(spec=ResourceContext)
    model = Mock(spec=BaseEmbeddingModelSetup)
    context.get_resource.return_value = model

    unconfigured = ChromaVectorStore(resource_context=context)
    unconfigured.open()
    assert unconfigured.embedding_model is None
    context.get_resource.assert_not_called()

    for source in ("encoder", model):
        store = ChromaVectorStore(embedding_model=source, resource_context=context)
        store.open()
        assert store.embedding_model is model
    context.get_resource.assert_called_once_with(
        "encoder", ResourceType.EMBEDDING_MODEL
    )


def test_chroma_client_modes_forward_options() -> None:
    settings_dict = {"anonymized_telemetry": False}

    with patch.object(chromadb, "EphemeralClient") as ephemeral:
        first = ChromaVectorStore(
            client_settings=settings_dict, tenant="t1", database="d1"
        )
        second = ChromaVectorStore(
            client_settings=settings_dict, tenant="t1", database="d1"
        )
        settings_dict["anonymized_telemetry"] = True
        _ = first.client
        _ = second.client
        assert ephemeral.call_count == 2
        first_kwargs = ephemeral.call_args_list[0].kwargs
        second_kwargs = ephemeral.call_args_list[1].kwargs
        assert first_kwargs["tenant"] == "t1"
        assert first_kwargs["database"] == "d1"
        assert isinstance(first_kwargs["settings"], Settings)
        assert isinstance(second_kwargs["settings"], Settings)
        assert first_kwargs["settings"] is not second_kwargs["settings"]
        assert first_kwargs["settings"].anonymized_telemetry is False
        assert second_kwargs["settings"].anonymized_telemetry is False

    with patch.object(chromadb, "PersistentClient") as persistent:
        store = ChromaVectorStore(
            persist_directory="/tmp/chroma-dir",
            tenant="t2",
            database="d2",
        )
        _ = store.client
        persistent.assert_called_once_with(
            path="/tmp/chroma-dir",
            settings=None,
            tenant="t2",
            database="d2",
        )

    with patch.object(chromadb, "HttpClient") as http_client:
        store = ChromaVectorStore(
            host="chroma.internal",
            port="9000",
            client_settings={"anonymized_telemetry": False},
            tenant="t3",
            database="d3",
        )
        _ = store.client
        http_client.assert_called_once()
        kwargs = http_client.call_args.kwargs
        assert kwargs["host"] == "chroma.internal"
        assert kwargs["port"] == 9000
        assert kwargs["tenant"] == "t3"
        assert kwargs["database"] == "d3"
        assert isinstance(kwargs["settings"], Settings)
        assert kwargs["settings"].anonymized_telemetry is False

    with patch(
        "flink_agentic_streams.integrations.vector_stores.chroma.chroma_vector_store.CloudClient"
    ) as cloud_client:
        store = ChromaVectorStore(
            api_key="cloud-secret-key",
            client_settings={"anonymized_telemetry": False},
            tenant="t4",
            database="d4",
        )
        _ = store.client
        cloud_client.assert_called_once()
        kwargs = cloud_client.call_args.kwargs
        assert kwargs["tenant"] == "t4"
        assert kwargs["database"] == "d4"
        assert kwargs["api_key"] == "cloud-secret-key"
        assert isinstance(kwargs["settings"], Settings)
        assert kwargs["settings"].anonymized_telemetry is False


@pytest.mark.parametrize(
    ("options", "match"),
    [
        ({"embedding_model": " "}, "embedding_model"),
        ({"persist_directory": " "}, "persist_directory"),
        ({"host": " "}, "host"),
        ({"api_key": " "}, "api_key"),
        ({"tenant": " "}, "tenant"),
        ({"tenant": None}, "tenant"),
        ({"database": " "}, "database"),
        ({"database": None}, "database"),
        ({"collection": " "}, "collection"),
        ({"collection": None}, "collection"),
        ({"collection_metadata": []}, "collection_metadata"),
        ({"collection_metadata": None}, "collection_metadata"),
        ({"auto_create_collection": "not-a-bool"}, "auto_create_collection"),
        ({"auto_create_collection": None}, "auto_create_collection"),
        ({"client_settings": "not-settings"}, "client_settings"),
        (
            {"client_settings": Settings(anonymized_telemetry=False)},
            "client_settings",
        ),
        (
            {"client_settings": {"chroma_server_http_port": "not-an-int"}},
            "client_settings",
        ),
        ({"host": "localhost", "port": 0}, "port"),
        ({"host": "localhost", "port": 65536}, "port"),
        ({"host": "localhost", "port": True}, "port"),
        ({"host": "localhost", "port": None}, "port"),
        ({"port": 8000}, "port requires host"),
        ({"persist_directory": "/tmp/db", "port": 8000}, "port requires host"),
        ({"api_key": "k", "port": 8000}, "port requires host"),
        ({"api_key": "k", "host": "localhost"}, "Conflicting Chroma client modes"),
        (
            {"api_key": "k", "persist_directory": "/tmp/db"},
            "Conflicting Chroma client modes",
        ),
        (
            {"host": "localhost", "persist_directory": "/tmp/db"},
            "Conflicting Chroma client modes",
        ),
        ({"name": "unexpected"}, "name"),
        ({"collection_name": "docs"}, "collection_name"),
    ],
)
def test_chroma_rejects_invalid_options(options: Dict[str, Any], match: str) -> None:
    with pytest.raises(ValueError, match=match):
        ChromaVectorStore(**options)


def test_chroma_validation_errors_do_not_expose_api_key() -> None:
    secret = "super-secret-chroma-api-key"
    with pytest.raises(ValueError, match="Conflicting Chroma client modes") as exc_info:
        ChromaVectorStore(api_key=secret, host="localhost")
    assert secret not in str(exc_info.value)


class MockEmbeddingModel(BaseEmbeddingModelSetup):
    _setup_configuration = EmbeddingSetupConfiguration

    def open(self) -> None:
        pass

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return {}

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        texts = _text_embedding_input(content, "mock")
        if isinstance(texts, str):
            return EmbeddingResult(self._vector(texts))
        return EmbeddingResult([self._vector(text) for text in texts])

    def _vector(self, text: str) -> list[float]:
        if "ChromaDB" in text:
            return [0.2, 0.3, 0.4, 0.5, 0.6]
        return [0.1, 0.2, 0.3, 0.4, 0.5]


def _populate_test_data(
    vector_store: ChromaVectorStore, collection_name: str | None = None
) -> List[Document]:
    """Private helper method to populate ChromaDB with test data."""
    vector_store.create_collection_if_not_exists(name=collection_name)
    documents = [
        Document(
            id="doc1",
            content="ChromaDB is a vector database for AI applications",
            metadata={"category": "database", "source": "test"},
        ),
        Document(
            id="doc2",
            content="Apache Flink Agents is an Agentic AI framework based on Apache Flink.",
            metadata={"category": "ai-agent", "source": "test"},
        ),
    ]
    vector_store.add(documents=documents, collection_name=collection_name)
    return documents


def test_client_is_initialized_once_under_concurrent_access(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Concurrent first access must not create multiple Chroma systems."""
    expected_client = MagicMock()
    start_barrier = Barrier(2)
    call_count = 0
    call_count_lock = Lock()

    def create_client(**kwargs: Any) -> MagicMock:
        nonlocal call_count
        with call_count_lock:
            call_count += 1
        # Release the GIL long enough for the other accessor to enter the
        # client factory when lazy initialization is not synchronized.
        time.sleep(0.1)
        return expected_client

    monkeypatch.setattr(chromadb, "PersistentClient", create_client)
    vector_store = ChromaVectorStore(
        embedding_model="mock_embeddings",
        persist_directory="/tmp/chroma-concurrent-client-test",
    )

    def get_client() -> Any:
        start_barrier.wait()
        return vector_store.client

    with ThreadPoolExecutor(max_workers=2) as executor:
        clients = list(executor.map(lambda _: get_client(), range(2)))

    assert all(client is expected_client for client in clients)
    assert call_count == 1


@pytest.mark.integration
def test_local_chroma_vector_store() -> None:
    """Test ChromaDB vector store with embedding model integration."""
    embedding_model = MockEmbeddingModel(connection="mock", model="mock_embeddings")

    def get_resource(name: str, resource_type: ResourceType) -> Resource:
        if resource_type == ResourceType.EMBEDDING_MODEL:
            return embedding_model
        else:
            msg = f"Unknown resource type: {resource_type}"
            raise ValueError(msg)

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    vector_store = ChromaVectorStore(
        embedding_model="mock_embeddings",
        collection="test_collection",
        resource_context=mock_ctx,
    )

    vector_store.open()

    _populate_test_data(vector_store, "test_collection")

    query = VectorStoreQuery(query_text="What is Flink Agent?", limit=1)

    result = vector_store.query(query)
    assert result is not None
    assert len(result.documents) == 1
    assert result.documents[0].id == "doc2"


@pytest.mark.integration
def test_collection_management() -> None:
    """Test ChromaDB vector store with embedding model integration."""
    embedding_model = MockEmbeddingModel(connection="mock", model="mock_embeddings")

    def get_resource(name: str, resource_type: ResourceType) -> Resource:
        if resource_type == ResourceType.EMBEDDING_MODEL:
            return embedding_model
        else:
            msg = f"Unknown resource type: {resource_type}"
            raise ValueError(msg)

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    vector_store = ChromaVectorStore(
        embedding_model="mock_embeddings",
        collection="test_collection",
        resource_context=mock_ctx,
    )

    assert vector_store.default_collection == "test_collection"
    vector_store.open()

    vector_store.create_collection_if_not_exists(
        name="collection_management", metadata={"key1": "value1", "key2": "value2"}
    )
    assert vector_store.get(collection_name="collection_management") == []

    vector_store.delete_collection(name="collection_management")

    with pytest.raises(NotFoundError):
        vector_store.get(collection_name="collection_management")


def test_writes_respect_client_batch_size() -> None:
    with patch.object(chromadb, "EphemeralClient") as factory:
        store = ChromaVectorStore()
        client = factory.return_value
        client.get_max_batch_size.return_value = 2
        collection = client.get_or_create_collection.return_value
        client.get_collection.return_value = collection
        docs = [
            Document(id=str(i), content=str(i), metadata={"i": i}, embedding=[1.0])
            for i in range(3)
        ]

        assert store.add(docs) == ["0", "1", "2"]
        store.update(docs)

        for write in (collection.add, collection.update):
            assert [c.kwargs["ids"] for c in write.call_args_list] == [
                ["0", "1"],
                ["2"],
            ]


@pytest.mark.parametrize("batch_size", [-1, 0])
def test_writes_reject_non_positive_batch_size(batch_size: int) -> None:
    with patch.object(chromadb, "EphemeralClient") as factory:
        store = ChromaVectorStore()
        factory.return_value.get_max_batch_size.return_value = batch_size
        doc = Document(id="1", content="test", embedding=[1.0])

        for write in (store.add, store.update):
            with pytest.raises(ValueError, match="batch size must be positive"):
                write([doc])


@pytest.mark.integration
@pytest.mark.parametrize("filters", [None, {"category": "b"}])
def test_empty_ids_match_nothing(tmp_path, filters: Dict[str, Any] | None) -> None:
    vs = ChromaVectorStore(persist_directory=str(tmp_path))
    vs.add(
        Document(
            id="doc1", content="alpha", metadata={"category": "b"}, embedding=[1.0]
        )
    )

    assert vs.get(ids=[], filters=filters, limit=1) == []
    vs.delete(ids=[], filters=filters)
    assert [doc.id for doc in vs.get()] == ["doc1"]


@pytest.mark.integration
def test_document_management() -> None:
    """Test ChromaDB vector store with embedding model integration."""
    embedding_model = MockEmbeddingModel(connection="mock", model="mock_embeddings")

    def get_resource(name: str, resource_type: ResourceType) -> Resource:
        if resource_type == ResourceType.EMBEDDING_MODEL:
            return embedding_model
        else:
            msg = f"Unknown resource type: {resource_type}"
            raise ValueError(msg)

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    vector_store = ChromaVectorStore(
        embedding_model="mock_embeddings",
        collection="test_collection",
        resource_context=mock_ctx,
    )

    vector_store.open()

    vector_store.create_collection_if_not_exists(
        name="document_management", metadata={"key1": "value1", "key2": "value2"}
    )

    expected_documents = _populate_test_data(vector_store, "document_management")
    expected_documents[0].embedding = None
    expected_documents[1].embedding = None

    # test get all documents
    documents = vector_store.get(collection_name="document_management")
    assert documents == expected_documents

    # test get specific document
    documents = vector_store.get(ids="doc1", collection_name="document_management")
    assert len(documents) == 1
    assert documents[0] == expected_documents[0]

    # test delete specific document
    vector_store.delete(ids="doc1", collection_name="document_management")
    documents = vector_store.get(collection_name="document_management")
    assert len(documents) == 1
    assert documents[0] == expected_documents[1]

    # test delete all documents
    vector_store.delete(collection_name="document_management")
    documents = vector_store.get(collection_name="document_management")
    assert documents == []

    # test delete from empty collection
    vector_store.delete(collection_name="document_management")
    documents = vector_store.get(collection_name="document_management")
    assert documents == []


# ---------------------------------------------------------------------------
# Filter DSL → ChromaDB `where` translator (pure-function unit tests, no
# ChromaDB client needed).
# ---------------------------------------------------------------------------
def test_translate_filters_empty_and_none() -> None:
    assert _translate_filters_to_chroma_where(None) is None
    assert _translate_filters_to_chroma_where({}) is None


def test_translate_filters_single_key_equality() -> None:
    assert _translate_filters_to_chroma_where({"k": "v"}) == {"k": "v"}


def test_translate_filters_multi_key_wraps_in_and() -> None:
    # Multi-key top-level → ChromaDB rejects without $and; translator adds it.
    out = _translate_filters_to_chroma_where({"k": "v", "n": 1})
    assert out == {"$and": [{"k": "v"}, {"n": 1}]}


@pytest.mark.parametrize(
    "filters",
    [
        {"n": {"$gt": 1}},
        {"$and": [{"k": "v"}, {"n": 1}]},
        {"$or": [{"k": "v"}, {"k": "x"}]},
        {"$not": {"k": "v"}},
    ],
)
def test_translate_filters_rejects_operators(filters: Dict[str, Any]) -> None:
    # Anything beyond equality shorthand is out-of-spec in the unified DSL.
    with pytest.raises(NotImplementedError, match=r"equality shorthand"):
        _translate_filters_to_chroma_where(filters)


# ---------------------------------------------------------------------------
# End-to-end filter coverage (against an in-memory ChromaDB).
# ---------------------------------------------------------------------------
class _FixedVecEmbeddingModel(MockEmbeddingModel):
    """Always returns the query vector that matches ``doc1`` exactly —
    lets the filter tests assert a deterministic score distribution
    without having to pass vectors manually.
    """

    def _vector(self, text: str) -> list[float]:
        return [1.0, 0.0, 0.0, 0.0, 0.0]


@pytest.fixture(scope="module")
def filter_store() -> ChromaVectorStore:
    """Reuse the same collection for read-only operations."""
    return _filter_test_store("filter_tests")


def _filter_test_store(collection: str) -> ChromaVectorStore:
    """Build a small ChromaVectorStore populated with three documents
    spanning enough metadata to exercise each filter shape.
    """
    embedding_model = _FixedVecEmbeddingModel(
        connection="mock", model="mock_embeddings"
    )

    def get_resource(name: str, resource_type: ResourceType) -> Resource:
        if resource_type == ResourceType.EMBEDDING_MODEL:
            return embedding_model
        msg = f"Unknown resource type: {resource_type}"
        raise ValueError(msg)

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    vector_store = ChromaVectorStore(
        embedding_model="mock_embeddings",
        collection=collection,
        resource_context=mock_ctx,
    )
    vector_store.open()
    vector_store.create_collection_if_not_exists(name=collection)
    vector_store.add(
        documents=[
            Document(
                id="doc1",
                content="alpha",
                metadata={"category": "a", "score": 10},
                embedding=[1.0, 0.0, 0.0, 0.0, 0.0],
            ),
            Document(
                id="doc2",
                content="beta",
                metadata={"category": "a", "score": 20},
                embedding=[0.0, 1.0, 0.0, 0.0, 0.0],
            ),
            Document(
                id="doc3",
                content="gamma",
                metadata={"category": "b", "score": 30},
                embedding=[0.0, 0.0, 1.0, 0.0, 0.0],
            ),
        ],
        collection_name=collection,
    )
    return vector_store


@pytest.mark.integration
def test_query_with_shorthand_equality_filter(filter_store: ChromaVectorStore) -> None:
    vs = filter_store
    result = vs.query(
        VectorStoreQuery(
            query_text="x",
            limit=5,
            collection_name="filter_tests",
            filters={"category": "a"},
        )
    )
    assert sorted(d.id for d in result.documents) == ["doc1", "doc2"]


@pytest.mark.integration
def test_query_with_multi_key_implicit_and_filter(
    filter_store: ChromaVectorStore,
) -> None:
    # Translator must wrap this into $and; raw ChromaDB would reject it.
    vs = filter_store
    result = vs.query(
        VectorStoreQuery(
            query_text="x",
            limit=5,
            collection_name="filter_tests",
            filters={"category": "a", "score": 20},
        )
    )
    assert [d.id for d in result.documents] == ["doc2"]


@pytest.mark.integration
def test_query_with_native_where_kwarg(filter_store: ChromaVectorStore) -> None:
    # Callers needing ChromaDB-native operators bypass the unified DSL by
    # passing `where=` through extra_args; the translator leaves it alone.
    vs = filter_store
    result = vs.query(
        VectorStoreQuery(
            query_text="x",
            limit=5,
            collection_name="filter_tests",
            extra_args={"where": {"score": {"$gte": 20}}},
        )
    )
    assert sorted(d.id for d in result.documents) == ["doc2", "doc3"]


@pytest.mark.integration
def test_query_scores_populated(filter_store: ChromaVectorStore) -> None:
    vs = filter_store
    result = vs.query(
        VectorStoreQuery(
            query_text="x",
            limit=3,
            collection_name="filter_tests",
        )
    )
    scores = {doc.id: doc.score for doc in result.documents}
    # The squared L2 distances are 0, 2 and 2.
    assert scores == pytest.approx({"doc1": 1.0, "doc2": 1 / 3, "doc3": 1 / 3})


@pytest.mark.integration
def test_get_with_filter(filter_store: ChromaVectorStore) -> None:
    vs = filter_store
    got = vs.get(collection_name="filter_tests", filters={"category": "b"})
    assert [d.id for d in got] == ["doc3"]


@pytest.mark.integration
def test_get_limits_and_explicit_ids(tmp_path) -> None:
    vs = ChromaVectorStore(
        collection="explicit_ids",
        persist_directory=str(tmp_path),
    )
    ids = [f"doc{i}" for i in range(101)]
    vs.add(
        documents=[
            Document(
                id=doc_id,
                content="sample",
                metadata={"category": "a"},
                embedding=[1.0, 0.0],
            )
            for doc_id in ids
        ]
    )
    assert {d.id for d in vs.get(ids=ids)} == set(ids)
    assert {d.id for d in vs.get(ids=ids[:2], limit=1)} == set(ids[:2])
    assert len(vs.get()) == 100
    assert len(vs.get(limit=2)) == 2
    assert {d.id for d in vs.get(limit=None)} == set(ids)


@pytest.mark.integration
def test_get_by_ids_ignores_filters_and_limit_and_skips_missing_ids(
    filter_store: ChromaVectorStore,
) -> None:
    vs = filter_store
    got = vs.get(
        ids=["doc1", "doc3", "missing"],
        filters={"category": "a"},
        limit=1,
    )
    assert {d.id for d in got} == {"doc1", "doc3"}


@pytest.mark.integration
def test_delete_by_id_ignores_filters() -> None:
    vs = _filter_test_store("delete_by_id")
    vs.delete(ids="doc3", filters={"category": "a"})
    assert {doc.id for doc in vs.get()} == {"doc1", "doc2"}


@pytest.mark.integration
def test_delete_with_filter() -> None:
    vs = _filter_test_store("delete_filter")
    vs.delete(collection_name="delete_filter", filters={"category": "a"})
    remaining = vs.get(collection_name="delete_filter")
    assert [d.id for d in remaining] == ["doc3"]


@pytest.mark.integration
def test_query_raises_on_operator_filter(filter_store: ChromaVectorStore) -> None:
    vs = filter_store
    with pytest.raises(NotImplementedError, match=r"equality shorthand"):
        vs.query(
            VectorStoreQuery(
                query_text="x",
                limit=5,
                collection_name="filter_tests",
                filters={"score": {"$gte": 20}},
            )
        )


# ---------------------------------------------------------------------------
# Update + collection discovery (other newly-added surface).
# ---------------------------------------------------------------------------
@pytest.mark.integration
def test_update_document() -> None:
    vs = _filter_test_store("update_document")
    updated = Document(
        id="doc1",
        content="alpha-v2",
        metadata={"category": "a", "score": 99},
        embedding=[0.5, 0.5, 0.0, 0.0, 0.0],
    )
    vs.update(documents=updated, collection_name="update_document")

    got = vs.get(ids="doc1", collection_name="update_document")
    assert len(got) == 1
    assert got[0].content == "alpha-v2"
    assert got[0].metadata["score"] == 99


@pytest.mark.integration
@pytest.mark.skipif(api_key is None, reason="TEST_API_KEY is not set")
def test_cloud_chroma_vector_store() -> None:
    """Test cloud ChromaDB vector store with embedding model integration."""
    embedding_model = MockEmbeddingModel(connection="mock", model="mock_embeddings")

    def get_resource(name: str, resource_type: ResourceType) -> Resource:
        if resource_type == ResourceType.EMBEDDING_MODEL:
            return embedding_model
        else:
            msg = f"Unknown resource type: {resource_type}"
            raise ValueError(msg)

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    cloud_kwargs: Dict[str, Any] = {
        "embedding_model": "mock_embeddings",
        "collection": "test_collection",
        "api_key": api_key,
        "resource_context": mock_ctx,
    }
    if tenant is not None:
        cloud_kwargs["tenant"] = tenant
    if database is not None:
        cloud_kwargs["database"] = database

    vector_store = ChromaVectorStore(**cloud_kwargs)

    vector_store.open()

    _populate_test_data(vector_store)

    query = VectorStoreQuery(query_text="What is Flink Agent?", limit=1)

    result = vector_store.query(query)
    assert result is not None
    assert len(result.documents) == 1
    assert result.documents[0].id == "doc2"
