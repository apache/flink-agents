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
################################################################################
from __future__ import annotations

import uuid
from functools import partial
from typing import TYPE_CHECKING, Any, ClassVar, Dict, List

# ``VectorStoreBase`` annotates the pydantic ``_stores`` PrivateAttr, so it
# must be imported at runtime (TC002 would move it into type-checking).
from mem0.vector_stores.base import VectorStoreBase  # noqa: TC002
from pydantic import Field, PrivateAttr
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.configuration import NonBlank
from flink_agentic_streams.api.resource import ResourceName
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import experimental
from flink_agentic_streams.api.vector_stores.vector_store import (
    BaseVectorStoreConfiguration,
    CollectionManageableVectorStore,
    Document,
    _finite_score,
    _maybe_cast_to_list,
    _no_score,
    _one_minus,
    _reciprocal_of_one_plus,
)

if TYPE_CHECKING:
    from collections.abc import Callable, Iterable
    from typing import TypedDict

    _Score = Callable[[Any], float | None]

    class _SearchRequest(TypedDict):
        """Keyword arguments of the native Mem0 search API."""

        query: str
        vectors: list[float]
        limit: int
        filters: dict[str, Any] | None


@experimental(since=V1_0_0)
class Mem0VectorStoreConfiguration(BaseVectorStoreConfiguration):
    """Options for the Mem0 vector store and its native provider."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.VectorStore.MEM0_VECTOR_STORE

    PROVIDER: ClassVar[ResourceOption[str]] = ResourceOption(
        "provider",
        str,
        required=True,
        constraint=NonBlank(),
        description="Mem0 vector store provider name (e.g. 'chroma', 'qdrant', 'pgvector').",
    )
    PROVIDER_CONFIG: ClassVar[ResourceOption[dict]] = ResourceOption(
        "provider_config",
        dict,
        default={},
        description="Provider-specific config dict passed to Mem0's VectorStoreFactory.",
    )
    COLLECTION: ClassVar[ResourceOption[str]] = ResourceOption(
        "collection",
        str,
        default="flink_agents_mem0_vs",
        constraint=NonBlank(),
        description="Default collection used when a caller does not specify one.",
    )


class Mem0VectorStore(CollectionManageableVectorStore):
    """flink-agents ``CollectionManageableVectorStore`` backed by Mem0's native stores.

    Lets flink-agents users access Mem0's broader vector-store ecosystem
    (pgvector, milvus, qdrant, redis, ...) through flink-agents' resource
    system.

    Mem0's ``VectorStoreBase`` is a single-collection API — one instance per
    ``collection_name``. This class keeps a lazy ``{collection_name -> Mem0
    store}`` cache and supplies the collection (or Baidu table) name
    to the driver when constructing each instance.

    Filters are forwarded to the underlying Mem0 store unchanged. The
    unified DSL is equality-only (see :class:`BaseVectorStore`), which
    matches the filter shape Mem0 itself emits for session scoping and
    which every Mem0 backend is guaranteed to honour.
    """

    _store_configuration = Mem0VectorStoreConfiguration

    provider: str
    provider_config: Dict[str, Any] = Field(
        default_factory=_store_configuration.PROVIDER_CONFIG.get_default_value,
    )
    collection: str = _store_configuration.COLLECTION.get_default_value()

    _stores: Dict[str, VectorStoreBase] = PrivateAttr(default_factory=dict)

    @property
    @override
    def default_collection(self) -> str:
        return self.collection

    @property
    @override
    def store_kwargs(self) -> Dict[str, Any]:
        return {}

    def _resolve(self, collection_name: str | None) -> Any:
        """Return the Mem0 store for ``collection_name``, creating it lazily."""
        name = collection_name or self.collection
        if name not in self._stores:
            from mem0.utils.factory import VectorStoreFactory

            name_key = "table_name" if self.provider == "baidu" else "collection_name"
            config = {**self.provider_config, name_key: name}
            self._stores[name] = VectorStoreFactory.create(self.provider, config)
        return self._stores[name]

    def _get_existing(self, collection_name: str | None) -> Any:
        """Return the Mem0 store for an existing collection, or raise."""
        name = collection_name or self.collection
        if name not in self._stores:
            err_msg = f"Collection {name!r} does not exist"
            raise ValueError(err_msg)
        return self._stores[name]

    @override
    def create_collection_if_not_exists(self, name: str, **kwargs: Any) -> None:
        self._resolve(name)

    @override
    def delete_collection(self, name: str) -> None:
        store = self._stores.pop(name, None)
        if store is None:
            err_msg = f"Collection {name!r} does not exist"
            raise ValueError(err_msg)
        store.delete_col()

    @override
    def _add_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> List[str]:
        store = self._resolve(collection_name)
        ids = [doc.id or str(uuid.uuid4()) for doc in documents]
        vectors = [doc.embedding for doc in documents]
        payloads = [{**doc.metadata, "data": doc.content} for doc in documents]
        store.insert(vectors=vectors, payloads=payloads, ids=ids)
        return ids

    @override
    def _query_embedding(
        self,
        embedding: List[float],
        limit: int = 10,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> List[Document]:
        store = self._get_existing(collection_name)
        request: _SearchRequest = {
            "query": "",
            "vectors": embedding,
            "limit": limit,
            "filters": filters,
        }
        search = _SEARCH.get(self.provider, _unscored_search)
        return search(store, request)

    @override
    def _update_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> None:
        store = self._get_existing(collection_name)
        for doc in documents:
            payload = {**doc.metadata, "data": doc.content}
            store.update(vector_id=doc.id, vector=doc.embedding, payload=payload)

    @override
    def get(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        limit: int | None = 100,
        **kwargs: Any,
    ) -> List[Document]:
        store = self._get_existing(collection_name)
        if ids is not None:
            docs: List[Document] = []
            for id_ in _maybe_cast_to_list(ids):
                if self.provider == "chroma":
                    # Mem0's Chroma get indexes the first parsed result even
                    # when no record exists. Keep its payload conversion, but
                    # handle the empty result before indexing it.
                    outputs = store._parse_output(store.collection.get(ids=[id_]))
                    output = outputs[0] if outputs else None
                else:
                    output = store.get(vector_id=id_)
                if output is None or getattr(output, "id", None) is None:
                    continue
                docs.append(
                    _document_from_payload(output.id, getattr(output, "payload", None))
                )
            return docs
        listed = store.list(filters=filters, limit=limit)
        return [
            _document_from_payload(getattr(r, "id", None), getattr(r, "payload", None))
            for r in _flatten_list(listed)
        ]

    @override
    def delete(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        store = self._get_existing(collection_name)
        if ids is not None:
            for id_ in _maybe_cast_to_list(ids):
                store.delete(vector_id=id_)
            return
        # No ids: delete everything matching ``filters`` (None = all). Mem0
        # has no bulk-delete-by-filter, so list-then-delete one by one — O(N).
        listed = store.list(filters=filters) if filters is not None else store.list()
        for r in _flatten_list(listed):
            rid = getattr(r, "id", None)
            if rid:
                store.delete(vector_id=rid)


def _flatten_list(result: Any) -> List[Any]:
    """Flatten Mem0's ``list()`` return shape.

    Some stores return ``List[OutputData]``, others return
    ``[[OutputData, ...]]`` (a single-element list of lists). Tolerate both.
    """
    if not result:
        return []
    if isinstance(result, list) and result and isinstance(result[0], list):
        return list(result[0])
    return list(result)


def _document_from_payload(
    id_: str | None, payload: Any, score: float | None = None
) -> Document:
    """Decode the payload shared by Mem0 search hits and ordinary reads."""
    metadata = dict(payload) if isinstance(payload, dict) else {}
    return Document(
        id=id_, content=metadata.pop("data", ""), metadata=metadata, score=score
    )


def _documents_from_hits(hits: Iterable[Any], to_score: _Score) -> list[Document]:
    """Decode a batch with the score convention selected by its query."""
    return [
        _document_from_payload(
            getattr(hit, "id", None),
            getattr(hit, "payload", None),
            to_score(getattr(hit, "score", None)),
        )
        for hit in hits
    ]


def _native_search(
    store: Any, request: _SearchRequest, *, to_score: _Score = _finite_score
) -> list[Document]:
    """Search a native driver with a single embedding and decode its hits."""
    hits = store.search(**request)
    return _documents_from_hits(hits, to_score)


def _chroma_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Use the metric on the Chroma collection bound to this driver."""
    from flink_agentic_streams.integrations.vector_stores.chroma.chroma_vector_store import (
        _chroma_score,
    )

    return _native_search(store, request, to_score=_chroma_score(store.collection))


def _upstash_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Upstash takes a batch even for one embedding."""
    hits = store.search(**(request | {"vectors": [request["vectors"]]}))
    return _documents_from_hits(hits, _finite_score)


def _weaviate_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Read hybrid hits before the Mem0 driver replaces missing scores with 1.0."""
    from weaviate.classes.query import Filter, MetadataQuery

    collection = store.client.collections.get(store.collection_name)
    scope_fields = ("user_id", "agent_id", "run_id")
    conditions = [
        Filter.by_property(key).equal(value)
        for key, value in (request["filters"] or {}).items()
        if key in scope_fields and value
    ]
    result = collection.query.hybrid(
        query="",
        vector=request["vectors"],
        limit=request["limit"],
        filters=Filter.all_of(conditions) if conditions else None,
        return_properties=[
            "hash",
            "created_at",
            "updated_at",
            *scope_fields,
            "data",
            "category",
        ],
        return_metadata=MetadataQuery(score=True),
    )
    documents = []
    for hit in result.objects:
        id_ = str(hit.uuid)
        payload = dict(hit.properties or {}, id=id_)
        for key in scope_fields:
            if payload.get(key) is None:
                payload.pop(key, None)
        score = None
        if hit.metadata is not None:
            score = (
                _one_minus(hit.metadata.distance)
                if hit.metadata.distance is not None
                else _finite_score(hit.metadata.score)
            )
        documents.append(_document_from_payload(id_, payload, score))
    return documents


def _search_named_index(
    store: Any,
    request: _SearchRequest,
    describe: Callable[[], _Score | None],
    errors: tuple[type[Exception], ...],
) -> list[Document]:
    """Read the index metric once if the search returned a usable raw score."""
    hits = store.search(**request)
    if not any(_finite_score(getattr(hit, "score", None)) is not None for hit in hits):
        return _documents_from_hits(hits, _no_score)

    try:
        rule = describe()
    except errors:
        # Index metadata can require privileges beyond those needed for search.
        rule = None
    return _documents_from_hits(hits, rule or _no_score)


def _qdrant_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Search the unnamed vector in the driver's collection."""
    from grpc import RpcError
    from qdrant_client.http.exceptions import ApiException

    def describe() -> _Score | None:
        vectors = store.client.get_collection(
            store.collection_name
        ).config.params.vectors
        if isinstance(vectors, dict):
            vectors = vectors.get("")
        return {
            "Cosine": _finite_score,
            "Dot": _finite_score,
            "Euclid": _reciprocal_of_one_plus,
            "Manhattan": _reciprocal_of_one_plus,
        }.get(getattr(vectors, "distance", None))

    return _search_named_index(
        store, request, describe, (ApiException, RpcError, OSError)
    )


_VECTOR_SCORES = {
    "L2": _reciprocal_of_one_plus,
    "IP": _finite_score,
    "COSINE": _finite_score,
}


def _field_metric(metrics: Iterable[str | None]) -> str | None:
    candidates = set(metrics)
    return candidates.pop() if len(candidates) == 1 else None


def _milvus_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Bind decoding and search to the same metric; Milvus checks it server-side."""
    from grpc import RpcError
    from pymilvus.exceptions import MilvusException

    try:
        # MilvusClient.list_indexes drops the field and metric from this RPC.
        indexes = store.client._get_connection().list_indexes(store.collection_name)
    except (MilvusException, RpcError, OSError):
        return _native_search(store, request, to_score=_no_score)
    metric = _field_metric(
        next((p.value for p in index.params if p.key == "metric_type"), None)
        for index in indexes
        if index.field_name == "vectors"
    )
    if metric not in _VECTOR_SCORES:
        return _native_search(store, request, to_score=_no_score)

    hits = store.client.search(
        collection_name=store.collection_name,
        data=[request["vectors"]],
        search_params={"metric_type": metric},
        limit=request["limit"],
        filter=store._create_filter(request["filters"]) if request["filters"] else None,
        output_fields=["*"],
    )
    return _documents_from_hits(store._parse_output(hits[0]), _VECTOR_SCORES[metric])


def _pinecone_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Describe the index addressed by the bound data-plane client."""
    from pinecone.exceptions import PineconeApiException, PineconeProtocolError
    from urllib3.exceptions import HTTPError

    hits = store.search(**request)
    if not hits:
        return []
    try:
        index = store.client.describe_index(store.collection_name)
    except (PineconeApiException, PineconeProtocolError, HTTPError, OSError):
        return _documents_from_hits(hits, _no_score)
    # Each data-plane host identifies one Pinecone index.
    host = store.index.config.host.removeprefix("https://").removeprefix("http://")
    rule = {
        "euclidean": _reciprocal_of_one_plus,
        "cosine": _finite_score,
        "dotproduct": _finite_score,
    }.get(index.metric, _no_score)
    return _documents_from_hits(hits, rule if index.host == host else _no_score)


def _valkey_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Read the distance metric from the embedding attribute in FT.INFO."""
    from valkey.exceptions import ConnectionError as ValkeyConnectionError
    from valkey.exceptions import ResponseError, TimeoutError
    from valkey.utils import str_if_bytes

    def fields(value: Any) -> dict:
        # RESP2 returns alternating keys and values; RESP3 returns maps.
        pairs = (
            value.items()
            if isinstance(value, dict)
            else zip(value[::2], value[1::2], strict=True)
        )
        return {str_if_bytes(k): str_if_bytes(v) for k, v in pairs}

    def describe() -> _Score | None:
        info = fields(store.client.ft(store.collection_name).info())
        for attribute in map(fields, info.get("attributes", [])):
            if attribute.get("identifier") == "embedding":
                index = fields(attribute.get("index", attribute))
                return {
                    "IP": _one_minus,
                    "COSINE": _one_minus,
                    "L2": _reciprocal_of_one_plus,
                }.get((index.get("distance_metric") or "").upper())
        return None

    return _search_named_index(
        store,
        request,
        describe,
        (ValkeyConnectionError, ResponseError, TimeoutError, OSError),
    )


def _faiss_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Use the loaded FAISS index, including when reopening a persisted index."""
    import faiss

    rule = {
        faiss.METRIC_L2: _reciprocal_of_one_plus,
        faiss.METRIC_INNER_PRODUCT: _finite_score,
    }.get(store.index.metric_type, _no_score)
    return _native_search(store, request, to_score=rule)


def _vertex_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Interpret MatchNeighbor.distance using the Vertex index configuration."""
    metadata = store.index.to_dict().get("metadata") or {}
    config = metadata.get("config") or {}
    rule = {
        "DOT_PRODUCT_DISTANCE": _finite_score,
        "COSINE_DISTANCE": _one_minus,
        "SQUARED_L2_DISTANCE": _reciprocal_of_one_plus,
        "L1_DISTANCE": _reciprocal_of_one_plus,
    }.get(config.get("distanceMeasureType"), _no_score)
    return _native_search(store, request, to_score=rule)


def _s3_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Use the response metric before the Mem0 driver discards it."""
    params = {
        "vectorBucketName": store.vector_bucket_name,
        "indexName": store.collection_name,
        "queryVector": {"float32": request["vectors"]},
        "topK": request["limit"],
        "returnMetadata": True,
        "returnDistance": True,
    }
    if request["filters"]:
        params["filter"] = request["filters"]
    result = store.client.query_vectors(**params)
    to_score = {"cosine": _one_minus, "euclidean": _reciprocal_of_one_plus}.get(
        result.get("distanceMetric"), _no_score
    )
    return _documents_from_hits(store._parse_output(result.get("vectors", [])), to_score)


def _baidu_search(store: Any, request: _SearchRequest) -> list[Document]:
    """Read the SDK response before the driver replaces absent scores with zero."""
    from pymochow.model.schema import VectorIndex
    from pymochow.model.table import (
        FloatVector,
        VectorSearchConfig,
        VectorTopkSearchRequest,
    )

    table = store._table
    metric = _field_metric(
        getattr(index.metric_type, "value", index.metric_type)
        for index in getattr(getattr(table, "schema", None), "indexes", ()) or ()
        if isinstance(index, VectorIndex) and index.field == "vector"
    )
    rule = _VECTOR_SCORES.get(metric, _no_score)
    sdk_request = VectorTopkSearchRequest(
        vector_field="vector",
        vector=FloatVector(request["vectors"]),
        limit=request["limit"],
        filter=store._create_filter(request["filters"]) if request["filters"] else None,
        config=VectorSearchConfig(ef=200),
    )
    hits = table.vector_search(request=sdk_request, projections=["id", "metadata"])
    documents = []
    for hit in hits.rows:
        row = hit.get("row", {})
        documents.append(
            _document_from_payload(
                row.get("id"), row.get("metadata"), rule(hit.get("score"))
            )
        )
    return documents


_cosine_distance_search = partial(_native_search, to_score=_one_minus)
_reciprocal_distance_search = partial(_native_search, to_score=_reciprocal_of_one_plus)
_unscored_search = partial(_native_search, to_score=_no_score)

_SEARCH = {
    "azure_ai_search": _native_search,
    "azure_mysql": _cosine_distance_search,
    "baidu": _baidu_search,
    "cassandra": _cosine_distance_search,
    "chroma": _chroma_search,
    "databricks": _native_search,
    "elasticsearch": _native_search,
    "faiss": _faiss_search,
    "milvus": _milvus_search,
    "mongodb": _native_search,
    "neptune": _reciprocal_distance_search,
    "opensearch": _native_search,
    "pgvector": _cosine_distance_search,
    "pinecone": _pinecone_search,
    "qdrant": _qdrant_search,
    "redis": _cosine_distance_search,
    "s3_vectors": _s3_search,
    "supabase": _cosine_distance_search,
    "turbopuffer": _native_search,
    "upstash_vector": _upstash_search,
    "valkey": _valkey_search,
    "vertex_ai_vector_search": _vertex_search,
    "weaviate": _weaviate_search,
}
