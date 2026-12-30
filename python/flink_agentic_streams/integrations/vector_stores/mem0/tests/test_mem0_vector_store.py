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
from __future__ import annotations

import hashlib
import os
import uuid
from contextlib import closing
from types import SimpleNamespace
from typing import Any, Dict, List
from unittest.mock import Mock, call, patch

import pytest

pytest.importorskip("mem0")

from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetup,
)
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.vector_stores.vector_store import (
    Document,
    VectorStoreQuery,
)
from flink_agentic_streams.integrations.vector_stores.mem0.mem0_vector_store import (
    Mem0VectorStore,
)


def _embed(text: str) -> List[float]:
    """Deterministic 8-dim vector derived from MD5 of the input."""
    digest = hashlib.md5(text.encode()).digest()
    return [b / 255.0 for b in digest[:8]]


def _doc(
    id_: str,
    content: str = "",
    metadata: Dict[str, Any] | None = None,
) -> Document:
    """Build a ``Document`` with a pre-computed embedding — matches how
    Mem0 hands data to the reverse adapter in practice.
    """
    return Document(
        id=id_,
        content=content or id_,
        metadata=metadata or {},
        embedding=_embed(content or id_),
    )


def test_mem0_defaults() -> None:
    store = Mem0VectorStore(provider="qdrant")
    assert store.embedding_model is None
    assert store.default_collection == "flink_agents_mem0_vs"
    assert store.provider_config == {}


@pytest.mark.parametrize(
    ("provider", "key"), [("qdrant", "collection_name"), ("baidu", "table_name")]
)
@patch("mem0.utils.factory.VectorStoreFactory.create")
def test_mem0_collection_overrides_provider_config(create, provider, key) -> None:
    options = {"host": "localhost", key: "ignored"}
    store = Mem0VectorStore(
        provider=provider, provider_config=options, collection="docs"
    )
    store.open()
    create.assert_not_called()
    store.add(_doc("a"))
    store.add(_doc("b"), collection_name="other")
    assert create.call_args_list == [
        call(provider, {"host": "localhost", key: "docs"}),
        call(provider, {"host": "localhost", key: "other"}),
    ]
    assert store.provider_config == options == {"host": "localhost", key: "ignored"}


def test_mem0_resolves_only_named_embedding_models() -> None:
    context = Mock(spec=ResourceContext)
    model = Mock(spec=BaseEmbeddingModelSetup)
    context.get_resource.return_value = model
    for source in ("encoder", model):
        store = Mem0VectorStore(
            provider="qdrant", embedding_model=source, resource_context=context
        )
        store.open()
        assert store.embedding_model is model
    context.get_resource.assert_called_once_with(
        "encoder", ResourceType.EMBEDDING_MODEL
    )


@pytest.mark.parametrize(
    ("options", "key"),
    [
        ({}, "provider"),
        ({"provider": " "}, "provider"),
        ({"provider": "qdrant", "collection": " "}, "collection"),
        ({"provider": "qdrant", "embedding_model": " "}, "embedding_model"),
        ({"provider": "qdrant", "provider_config": []}, "provider_config"),
        ({"provider": "qdrant", "collection_name": "docs"}, "collection_name"),
    ],
)
def test_mem0_rejects_invalid_options(options, key) -> None:
    with pytest.raises(ValueError, match=key):
        Mem0VectorStore(**options)


# ---------------------------------------------------------------------------
# Test harness
# ---------------------------------------------------------------------------
def _make_store(tmp_path, *, collection: str = "default_col") -> Mem0VectorStore:
    """Construct a :class:`Mem0VectorStore` backed by Mem0's chroma provider
    in persistent mode under ``tmp_path``.

    No ``embedding_model`` is configured: Mem0 always hands us pre-computed
    vectors, so the reverse adapter never needs to auto-embed.
    """
    pytest.importorskip("chromadb")
    vs = Mem0VectorStore(
        provider="chroma",
        provider_config={"path": str(tmp_path)},
        collection=collection,
    )
    vs.open()
    return vs


# ---------------------------------------------------------------------------
# Collection management
# ---------------------------------------------------------------------------
@pytest.mark.integration
def test_create_collection_if_not_exists_creates_lazily(tmp_path) -> None:
    vs = _make_store(tmp_path)
    assert len(vs._stores) == 0  # cache starts empty
    vs.create_collection_if_not_exists("fresh")
    assert "fresh" in vs._stores


@pytest.mark.integration
def test_delete_collection_raises_when_missing(tmp_path) -> None:
    vs = _make_store(tmp_path)
    with pytest.raises(ValueError):
        vs.delete_collection("never_created")


@pytest.mark.integration
def test_delete_collection_removes_from_cache(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.create_collection_if_not_exists("some_col")
    vs.delete_collection("some_col")
    assert "some_col" not in vs._stores


# ---------------------------------------------------------------------------
# Read paths must not silently materialize a collection
# ---------------------------------------------------------------------------
@pytest.mark.integration
@pytest.mark.parametrize(
    ("method", "kwargs"),
    [
        ("get", {"ids": "x"}),
        ("delete", {"ids": "x"}),
        ("_query_embedding", {"embedding": [0.1] * 8, "limit": 5}),
        ("update", {"documents": _doc("x")}),
    ],
    ids=["get", "delete", "query", "update"],
)
def test_missing_collection_is_not_created(tmp_path, method, kwargs) -> None:
    vs = _make_store(tmp_path)
    with pytest.raises(ValueError):
        getattr(vs, method)(collection_name="nope", **kwargs)
    assert "nope" not in vs._stores


# ---------------------------------------------------------------------------
# Write paths do lazy-create
# ---------------------------------------------------------------------------
@pytest.mark.integration
def test_add_lazy_creates_collection(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.add(
        documents=[_doc("id_a", "hello world", {"k": "v"})],
        collection_name="fresh_col",
    )
    assert "fresh_col" in vs._stores


@pytest.mark.integration
def test_add_uses_collection_when_none(tmp_path) -> None:
    vs = _make_store(tmp_path, collection="the_default")
    assert vs.default_collection == "the_default"
    vs.add(documents=[_doc("x", "hi")])
    assert "the_default" in vs._stores


# ---------------------------------------------------------------------------
# CRUD round-trip
# ---------------------------------------------------------------------------
@pytest.mark.integration
def test_add_and_get_by_ids(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.add(
        documents=[
            _doc("a", "alpha", {"kind": "x"}),
            _doc("b", "beta", {"kind": "y"}),
        ],
        collection_name="roundtrip",
    )
    got = vs.get(ids=["a"], collection_name="roundtrip")
    assert len(got) == 1
    assert got[0].id == "a"
    assert got[0].content == "alpha"
    assert got[0].metadata == {"kind": "x"}


@pytest.mark.integration
def test_get_limits_without_ids(tmp_path) -> None:
    vs = _make_store(tmp_path)
    docs = [_doc(f"d{i}", f"c{i}") for i in range(101)]
    vs.add(documents=docs, collection_name="getall")
    assert len(vs.get(collection_name="getall")) == 100
    assert len(vs.get(collection_name="getall", limit=2)) == 2
    got = vs.get(collection_name="getall", limit=None)
    assert {d.id for d in got} == {d.id for d in docs}


@pytest.mark.integration
def test_get_skips_missing_ids(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.add(documents=[_doc("found", "value")], collection_name="missing_ids")

    assert vs.get(ids="missing", collection_name="missing_ids") == []
    got = vs.get(ids=["missing", "found", "missing"], collection_name="missing_ids")
    assert [doc.id for doc in got] == ["found"]
    assert got[0].content == "value"


@pytest.mark.integration
def test_get_propagates_chroma_read_errors(tmp_path, monkeypatch) -> None:
    vs = _make_store(tmp_path)
    vs.create_collection_if_not_exists("read_errors")
    store = vs._stores["read_errors"]

    def fail_get(*args: Any, **kwargs: Any) -> None:
        msg = "Storage unavailable"
        raise RuntimeError(msg)

    monkeypatch.setattr(type(store.collection), "get", fail_get)
    with pytest.raises(RuntimeError, match="Storage unavailable"):
        vs.get(ids="id", collection_name="read_errors")


@pytest.mark.integration
def test_query_embedding_returns_all_when_limit_covers(tmp_path) -> None:
    # Adapter-style usage: Mem0 holds pre-computed vectors and routes
    # straight through the protected embedding hook.
    vs = _make_store(tmp_path)
    vs.add(
        documents=[_doc("a", "alpha"), _doc("b", "beta")],
        collection_name="qtest",
    )
    docs = vs._query_embedding(
        embedding=_embed("alpha"),
        limit=5,
        collection_name="qtest",
    )
    assert {d.id for d in docs} == {"a", "b"}
    scores = {doc.id: doc.score for doc in docs}
    assert scores["a"] == pytest.approx(1.0)
    assert 0 < scores["b"] < scores["a"]


@pytest.mark.parametrize(
    ("space", "expected"), [("l2", 0.1), ("cosine", -1.0), ("ip", -2.0)]
)
@pytest.mark.integration
def test_chroma_paths_use_the_opened_collections_metric(tmp_path, space, expected):
    pytest.importorskip("chromadb")
    from flink_agentic_streams.integrations.vector_stores.chroma.chroma_vector_store import (
        ChromaVectorStore,
    )

    direct = ChromaVectorStore(
        embedding_model="unused", collection="facts", persist_directory=str(tmp_path)
    )
    collection = direct.client.create_collection(
        "facts", metadata={"hnsw:space": space}
    )
    collection.add(
        ids=["hit"],
        embeddings=[[-1.0, 0.0]],
        documents=["fact"],
        metadatas=[{"data": "fact"}],
    )
    wrapped = Mem0VectorStore(
        provider="chroma", collection="facts", provider_config={"client": direct.client}
    )
    wrapped.create_collection_if_not_exists("facts")
    for store in (direct, wrapped):
        (hit,) = store._query_embedding([2.0, 0.0], limit=1)
        assert hit.id == "hit"
        assert hit.score == pytest.approx(expected)


@pytest.mark.integration
def test_update_overwrites_document(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.add(
        documents=[_doc("a", "old", {"k": "v"})],
        collection_name="upd",
    )
    vs.update(
        documents=_doc("a", "new", {"k": "w"}),
        collection_name="upd",
    )
    got = vs.get(ids=["a"], collection_name="upd")
    assert got[0].content == "new"
    assert got[0].metadata == {"k": "w"}


@pytest.mark.integration
def test_delete_by_ids(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.add(
        documents=[_doc("a", "alpha"), _doc("b", "beta")],
        collection_name="del",
    )
    vs.delete(ids="a", collection_name="del")
    remaining = vs.get(collection_name="del")
    assert {d.id for d in remaining} == {"b"}


@pytest.mark.integration
def test_delete_by_filters(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.add(
        documents=[
            _doc("a", "alpha", {"kind": "x"}),
            _doc("b", "beta", {"kind": "y"}),
        ],
        collection_name="delf",
    )
    vs.delete(filters={"kind": "x"}, collection_name="delf")
    remaining = vs.get(collection_name="delf")
    assert {d.id for d in remaining} == {"b"}


@pytest.mark.integration
def test_delete_all_when_no_selector(tmp_path) -> None:
    vs = _make_store(tmp_path)
    vs.add(
        documents=[_doc("a", "alpha"), _doc("b", "beta")],
        collection_name="dall",
    )
    vs.delete(collection_name="dall")
    assert vs.get(collection_name="dall") == []


# ---------------------------------------------------------------------------
# Document <-> Mem0 payload round-trip
# ---------------------------------------------------------------------------
@pytest.mark.integration
def test_data_payload_roundtrip(tmp_path) -> None:
    """``Document.content`` stores as Mem0's payload ``"data"`` key; reads
    extract it back into content while keeping other metadata keys intact.
    """
    vs = _make_store(tmp_path)
    vs.add(
        documents=[_doc("x", "my text", {"u": "u1"})],
        collection_name="roundtrip_data",
    )
    got = vs.get(ids=["x"], collection_name="roundtrip_data")
    assert got[0].content == "my text"
    # "data" must not leak back into metadata.
    assert got[0].metadata == {"u": "u1"}


# ---------------------------------------------------------------------------
# embedding_model-not-configured path
# ---------------------------------------------------------------------------
@pytest.mark.integration
def test_auto_embed_without_model_raises(tmp_path) -> None:
    """Without an ``embedding_model`` configured, any path that tries to
    auto-embed raises a clear ``TypeError`` — callers must either set one
    or pre-compute vectors (the Mem0-style usage this adapter is built for).
    """
    vs = _make_store(tmp_path)
    vs.create_collection_if_not_exists("no_emb")
    with pytest.raises(TypeError, match="No embedding model configured"):
        vs.add(
            documents=[Document(id="x", content="no embedding")],
            collection_name="no_emb",
        )
    with pytest.raises(TypeError, match="No embedding model configured"):
        vs.query(VectorStoreQuery(query_text="search"))


def _store(provider, driver) -> Mem0VectorStore:
    store = Mem0VectorStore(provider=provider, collection="facts")
    store._stores["facts"] = driver
    return store


def _hit(score) -> SimpleNamespace:
    return SimpleNamespace(id="hit", payload={"data": "fact"}, score=score)


@pytest.mark.parametrize(
    ("metric", "scores"),
    [
        ("Euclid", [1.0, 0.25]),
        ("Manhattan", [1.0, 0.25]),
        ("Cosine", [1.0, 1.0]),
        ("Dot", [4.0, 1.0]),
    ],
)
def test_qdrant_reads_relevance_from_existing_collection(metric, scores) -> None:
    from qdrant_client import QdrantClient, models

    with closing(QdrantClient(":memory:")) as client:
        client.create_collection(
            "facts",
            vectors_config=models.VectorParams(
                size=2, distance=models.Distance(metric)
            ),
        )
        store = Mem0VectorStore(
            provider="qdrant",
            collection="facts",
            provider_config={"client": client, "embedding_model_dims": 2},
        )
        store.add(
            [
                Document(id=str(uuid.uuid4()), content="same", embedding=[1.0, 0.0]),
                Document(id=str(uuid.uuid4()), content="other", embedding=[4.0, 0.0]),
            ]
        )
        hits = store._query_embedding([1.0, 0.0], limit=2)
        assert [doc.score for doc in hits] == pytest.approx(scores)


def test_qdrant_reads_the_current_metric_after_a_collection_rebuild() -> None:
    from qdrant_client import QdrantClient, models

    with closing(QdrantClient(":memory:")) as client:
        store = Mem0VectorStore(
            provider="qdrant",
            collection="facts",
            provider_config={"client": client, "embedding_model_dims": 2},
        )
        for metric, expected in [
            (models.Distance.EUCLID, 0.25),
            (models.Distance.DOT, 4.0),
        ]:
            client.create_collection(
                "facts", vectors_config=models.VectorParams(size=2, distance=metric)
            )
            store.add(
                Document(id=str(uuid.uuid4()), content="fact", embedding=[4.0, 0.0])
            )
            with patch.object(
                client, "get_collection", wraps=client.get_collection
            ) as describe:
                (hit,) = store._query_embedding([1.0, 0.0], limit=1)
            assert (hit.content, hit.score) == ("fact", expected)
            describe.assert_called_once_with("facts")
            client.delete_collection("facts")


def test_milvus_search_can_succeed_without_index_privileges() -> None:
    pytest.importorskip("pymilvus")
    from grpc import RpcError

    driver = Mock(collection_name="facts")
    driver.search.return_value = [_hit(0.0)]
    driver.client._get_connection.return_value.list_indexes.side_effect = RpcError(
        "denied"
    )
    hits = _store("milvus", driver)._query_embedding([1.0], limit=1)
    assert [(hit.id, hit.score) for hit in hits] == [("hit", None)]
    driver.search.side_effect = PermissionError("search denied")
    with pytest.raises(PermissionError, match="search denied"):
        _store("milvus", driver)._query_embedding([1.0])


def test_milvus_submits_the_described_metric_with_the_search() -> None:
    pytest.importorskip("pymilvus")
    from mem0.vector_stores.milvus import MilvusDB

    driver = MilvusDB.__new__(MilvusDB)
    driver.collection_name = "facts"
    driver.client = Mock()
    describe = driver.client._get_connection.return_value.list_indexes
    describe.return_value = [
        SimpleNamespace(
            field_name="vectors",
            params=[SimpleNamespace(key="metric_type", value="L2")],
        )
    ]
    driver.client.search.return_value = [
        [{"id": "far", "entity": {"metadata": {"data": "hit"}}, "distance": 3.0}]
    ]
    docs = _store("milvus", driver)._query_embedding([1.0, 0.0], limit=1)

    describe.assert_called_once_with("facts")
    driver.client.search.assert_called_once_with(
        collection_name="facts",
        data=[[1.0, 0.0]],
        limit=1,
        filter=None,
        output_fields=["*"],
        search_params={"metric_type": "L2"},
    )
    assert [(doc.id, doc.score) for doc in docs] == [("far", 0.25)]


@pytest.mark.integration
def test_milvus_reopens_existing_inner_product_index() -> None:
    uri = os.environ.get("MILVUS_URI")
    if not uri:
        pytest.skip("MILVUS_URI is not set")
    from pymilvus import MilvusClient

    collection = f"score_test_{uuid.uuid4().hex}"
    token = os.environ.get("MILVUS_TOKEN", "")
    client = MilvusClient(uri=uri, token=token)
    try:
        client.create_collection(
            collection,
            dimension=2,
            id_type="string",
            max_length=64,
            vector_field_name="vectors",
            metric_type="IP",
            consistency_level="Strong",
        )
        try:
            store = Mem0VectorStore(
                provider="milvus",
                collection=collection,
                provider_config={
                    "url": uri,
                    "token": token,
                    "db_name": "default",
                    "embedding_model_dims": 2,
                    "metric_type": "L2",
                },
            )
            store.add(Document(id="hit", content="fact", embedding=[-0.5, 0.0]))
            (hit,) = store._query_embedding([1.0, 0.0], limit=1)
            assert (hit.id, hit.score) == ("hit", -0.5)
        finally:
            client.drop_collection(collection)
    finally:
        client.close()


def test_faiss_reopened_index_uses_stored_metric(tmp_path) -> None:
    pytest.importorskip("faiss")

    def open_store(strategy) -> Mem0VectorStore:
        store = Mem0VectorStore(
            provider="faiss",
            collection="facts",
            provider_config={
                "path": str(tmp_path),
                "embedding_model_dims": 2,
                "distance_strategy": strategy,
            },
        )
        store.create_collection_if_not_exists("facts")
        return store

    open_store("inner_product").add(
        Document(id="hit", content="fact", embedding=[-1.0, 0.0])
    )
    (hit,) = open_store("euclidean")._query_embedding([1.0, 0.0], limit=1)
    assert (hit.id, hit.score) == ("hit", -1.0)


@pytest.mark.parametrize(
    "info",
    [
        {
            "attributes": [
                [b"identifier", b"embedding", b"index", [b"distance_metric", b"IP"]]
            ]
        },
        {
            b"attributes": [
                {b"identifier": b"embedding", b"index": {b"distance_metric": b"IP"}}
            ]
        },
    ],
)
def test_valkey_reads_inner_product_distance_from_search_schema(info) -> None:
    pytest.importorskip("valkey")
    driver = Mock(collection_name="facts")
    driver.client.ft.return_value.info.return_value = info
    driver.search.return_value = [_hit(None), _hit(0.0), _hit(1.5)]
    hits = _store("valkey", driver)._query_embedding([1.0], limit=3)
    assert [hit.score for hit in hits] == [None, 1.0, -0.5]
    assert driver.mock_calls == [
        call.search(query="", vectors=[1.0], limit=3, filters=None),
        call.client.ft("facts"),
        call.client.ft().info(),
    ]


@pytest.mark.parametrize("scores", [[], [None, float("nan"), float("inf"), "invalid"]])
def test_valkey_skips_metadata_when_no_hit_has_a_usable_score(scores) -> None:
    pytest.importorskip("valkey")
    driver = Mock(collection_name="facts")
    driver.client.ft.return_value.info.return_value = {}
    driver.search.return_value = [
        SimpleNamespace(id=str(i), payload={"data": "fact"}, score=score)
        for i, score in enumerate(scores)
    ]
    hits = _store("valkey", driver)._query_embedding([1.0])
    assert [(hit.id, hit.score) for hit in hits] == [
        (str(i), None) for i in range(len(scores))
    ]
    driver.client.ft.assert_not_called()


def test_valkey_keeps_hits_when_only_the_metadata_read_is_denied() -> None:
    pytest.importorskip("valkey")
    from valkey.exceptions import ResponseError

    driver = Mock(collection_name="facts")
    store = _store("valkey", driver)
    driver.client.ft.return_value.info.side_effect = ResponseError("metadata denied")
    driver.search.return_value = [
        SimpleNamespace(id="b", payload={"data": "first"}, score=0),
        SimpleNamespace(id="a", payload={"data": "second"}, score=2),
    ]

    hits = store._query_embedding([1.0])
    assert [(hit.id, hit.content, hit.score) for hit in hits] == [
        ("b", "first", None),
        ("a", "second", None),
    ]

    driver.search.side_effect = ResponseError("search denied")
    with pytest.raises(ResponseError, match="search denied"):
        store._query_embedding([1.0])
    driver.client.ft.return_value.info.assert_called_once_with()


def test_pinecone_describes_the_bound_host() -> None:
    pytest.importorskip("pinecone")
    driver = Mock(collection_name="facts")
    driver.index.config.host = "https://facts.example"
    index = SimpleNamespace(host="facts.example", metric="euclidean")
    driver.client.describe_index.return_value = index
    driver.search.return_value = [_hit(3.0)]
    store = _store("pinecone", driver)
    assert store._query_embedding([1.0])[0].score == 0.25
    driver.client.describe_index.assert_called_once_with("facts")
    index.host = "another.example"
    assert store._query_embedding([1.0])[0].score is None


def test_vertex_returns_native_dot_product() -> None:
    driver = Mock()
    driver.index.to_dict.return_value = {
        "metadata": {"config": {"distanceMeasureType": "DOT_PRODUCT_DISTANCE"}}
    }
    driver.search.return_value = [_hit(-0.5)]
    assert (
        _store("vertex_ai_vector_search", driver)._query_embedding([1.0])[0].score
        == -0.5
    )


@pytest.mark.parametrize(
    ("metrics", "expected"),
    [
        (["L2"], [1.0, 0.25, None]),
        (["IP"], [0.0, 3.0, None]),
        (["IP", "L2"], [None, None, None]),
    ],
)
def test_baidu_reads_scores_before_driver_defaults(metrics, expected) -> None:
    pytest.importorskip("pymochow")
    from mem0.vector_stores.baidu import BaiduDB
    from pymochow.model.enum import IndexType, MetricType
    from pymochow.model.schema import Schema, VectorIndex

    table = Mock()
    table.schema = Schema(
        fields=[],
        indexes=[
            VectorIndex(f"idx{i}", IndexType.HNSW, "vector", MetricType[m])
            for i, m in enumerate(metrics)
        ],
    )
    table.vector_search.return_value.rows = [
        {"row": {"id": "a", "metadata": {"data": "alpha"}}, "score": 0.0},
        {"row": {"id": "b", "metadata": {"data": "beta"}}, "score": 3.0},
        {"row": {"id": "c", "metadata": {"data": "gamma"}}},
    ]
    driver = BaiduDB.__new__(BaiduDB)
    driver._table = table
    filters = {"user_id": "job"}
    driver.search(query="", vectors=[1.0], limit=3, filters=filters)
    native_call = table.vector_search.call_args.kwargs
    hits = _store("baidu", driver)._query_embedding([1.0], limit=3, filters=filters)
    call = table.vector_search.call_args.kwargs
    assert call["request"].to_dict() == native_call["request"].to_dict()
    assert call["projections"] == native_call["projections"]
    assert [h.content for h in hits] == ["alpha", "beta", "gamma"]
    assert [h.score for h in hits] == expected


@pytest.mark.parametrize(
    ("provider", "values", "scores"),
    [
        ("elasticsearch", [1.5, 0.0, -0.5, None], [1.5, 0.0, -0.5, None]),
        ("pgvector", [0.0, 1.0, 1.5, None], [1.0, 0.0, -0.5, None]),
        ("neptune", [0.0, 3.0, -0.5, None], [1.0, 0.25, None, None]),
        ("custom", [1, 0, -1, None], [None] * 4),
    ],
)
def test_native_search_returns_relevance_in_driver_order(provider, values, scores):
    store = Mem0VectorStore(provider=provider, collection="facts")
    driver = Mock()
    store._stores["facts"] = driver
    driver.search.return_value = [
        SimpleNamespace(id=str(i), payload={"data": "fact"}, score=value)
        for i, value in enumerate(values)
    ]
    embedding = [1.0, 0.0]
    docs = store._query_embedding(embedding, limit=4, filters={"user_id": "a"})
    driver.search.assert_called_once_with(
        query="", vectors=embedding, limit=4, filters={"user_id": "a"}
    )
    assert [(doc.id, doc.score) for doc in docs] == list(
        zip(["0", "1", "2", "3"], scores, strict=True)
    )


@pytest.mark.parametrize(
    ("metric", "expected"),
    [("cosine", 0.5), ("euclidean", 1 / 1.5), ("unknown", None), (None, None)],
)
def test_s3_scores_use_query_response_metric(metric, expected):
    pytest.importorskip("boto3")
    from mem0.vector_stores.s3_vectors import S3Vectors

    driver = S3Vectors.__new__(S3Vectors)
    driver.vector_bucket_name = "bucket"
    driver.collection_name = "facts"
    driver.client = Mock()
    response = {
        "vectors": [
            {"key": "scored", "metadata": {"data": "fact"}, "distance": 0.5},
            {"key": "unscored"},
        ]
    }
    if metric is not None:
        response["distanceMetric"] = metric
    driver.client.query_vectors.return_value = response

    hits = _store("s3_vectors", driver)._query_embedding(
        [1.0, 0.0], limit=2, filters={"user_id": "job"}
    )
    driver.client.query_vectors.assert_called_once_with(
        vectorBucketName="bucket",
        indexName="facts",
        queryVector={"float32": [1.0, 0.0]},
        topK=2,
        filter={"user_id": "job"},
        returnMetadata=True,
        returnDistance=True,
    )
    assert [(hit.id, hit.content, hit.score) for hit in hits] == [
        ("scored", "fact", expected),
        ("unscored", "", None),
    ]


def test_get_ignores_the_native_drivers_placeholder_score():
    store = Mem0VectorStore(provider="opensearch", collection="facts")
    driver = Mock()
    store._stores["facts"] = driver
    hit = SimpleNamespace(id="hit", payload={"data": "fact"}, score=1.0)
    driver.get.return_value = hit
    driver.list.return_value = [hit]
    assert store.get(ids="hit")[0].score is None
    assert store.get()[0].score is None


def test_upstash_sends_a_batch_for_one_query():
    store = Mem0VectorStore(provider="upstash_vector", collection="facts")
    driver = Mock()
    driver.search.return_value = []
    store._stores["facts"] = driver
    store._query_embedding([1.0, 0.0])
    driver.search.assert_called_once_with(
        query="", vectors=[[1.0, 0.0]], limit=10, filters=None
    )


def test_weaviate_preserves_hybrid_request_and_distinguishes_unscored_hits():
    pytest.importorskip("weaviate")
    from mem0.vector_stores.weaviate import Weaviate

    driver = Weaviate.__new__(Weaviate)
    driver.collection_name = "facts"
    driver.client = Mock()
    hybrid = driver.client.collections.get.return_value.query.hybrid
    hybrid.return_value.objects = [
        SimpleNamespace(
            uuid=str(i),
            properties={"data": "fact", "agent_id": None},
            metadata=SimpleNamespace(score=value, distance=None),
        )
        for i, value in enumerate([1.0, 0.0, None])
    ]
    embedding = [1.0, 0.0]
    filters = {"user_id": "job", "agent_id": "", "topic": None}
    driver.search("", embedding, limit=3, filters=filters)
    original_request = hybrid.call_args
    store = Mem0VectorStore(provider="weaviate", collection="facts")
    store._stores["facts"] = driver

    hits = store._query_embedding(embedding, limit=3, filters=filters)
    assert hybrid.call_args == original_request
    assert [(hit.content, hit.metadata, hit.score) for hit in hits] == [
        ("fact", {"id": "0"}, 1.0),
        ("fact", {"id": "1"}, 0.0),
        ("fact", {"id": "2"}, None),
    ]


@pytest.mark.parametrize("metric", ["cosine_distance", "euclidean_squared"])
def test_turbopuffer_preserves_the_drivers_relevance_score(metric, monkeypatch) -> None:
    pytest.importorskip("turbopuffer")
    from mem0.vector_stores import turbopuffer

    client = Mock()
    monkeypatch.setattr(turbopuffer, "TurbopufferClient", client)
    query = client.return_value.namespace.return_value.query
    query.return_value.rows = [
        Mock(model_dump=Mock(return_value={"id": "exact", "$dist": 0.0})),
        Mock(model_dump=Mock(return_value={"id": "other", "$dist": 1.0})),
    ]
    store = Mem0VectorStore(
        provider="turbopuffer",
        collection="facts",
        provider_config={
            "api_key": "test",
            "embedding_model_dims": 2,
            "distance_metric": metric,
        },
    )
    store.create_collection_if_not_exists("facts")

    hits = store._query_embedding([1.0, 0.0])
    assert [(hit.id, hit.score) for hit in hits] == [("exact", 1.0), ("other", 0.0)]
