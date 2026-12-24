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

import uuid
from collections.abc import Mapping
from threading import Lock
from typing import TYPE_CHECKING, Any, ClassVar, Dict, Generator, List

import chromadb

# ``ClientAPI`` annotates the pydantic ``__client`` private attribute, so it
# must be imported at runtime (TC002 would move it into type-checking).
from chromadb import ClientAPI as ChromaClient  # noqa: TC002
from chromadb import CloudClient
from chromadb.config import Settings
from pydantic import Field
from typing_extensions import override

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.configuration import NonBlank, NumericRange
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import experimental
from flink_agents.api.vector_stores.vector_store import (
    BaseVectorStoreConfiguration,
    CollectionManageableVectorStore,
    Document,
    _no_score,
    _one_minus,
    _reciprocal_of_one_plus,
)

if TYPE_CHECKING:
    from collections.abc import Callable

DEFAULT_COLLECTION = "flink_agents_chroma_collection"

# ChromaDB's collection.add() has a hard per-call record-count ceiling;
# anything larger must be split.
_MAX_CHUNK_SIZE = 41665

# Chroma's embedded clients share a process-wide System cache whose initial
# startup is not synchronized. Serialize client construction so concurrent
# first access cannot observe a RustBindingsAPI before its bindings are ready.
_CHROMA_CLIENT_CREATION_LOCK = Lock()


@experimental(since=V1_0_0)
class ChromaVectorStoreConfiguration(BaseVectorStoreConfiguration):
    """Options for the ChromaDB vector store."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.VectorStore.CHROMA_VECTOR_STORE

    PERSIST_DIRECTORY: ClassVar[ResourceOption[str]] = ResourceOption(
        "persist_directory",
        str,
        constraint=NonBlank(),
        description=(
            "Directory for persistent storage. Mutually exclusive with host "
            "and api_key."
        ),
    )
    HOST: ClassVar[ResourceOption[str]] = ResourceOption(
        "host",
        str,
        constraint=NonBlank(),
        description=(
            "Host for ChromaDB server connection. Mutually exclusive with "
            "persist_directory and api_key."
        ),
    )
    PORT: ClassVar[ResourceOption[int]] = ResourceOption(
        "port",
        int,
        default=8000,
        constraint=NumericRange.closed(1, 65535),
        description="Port for ChromaDB server connection. Requires host to be set.",
    )
    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key",
        str,
        constraint=NonBlank(),
        description=(
            "API key for Chroma Cloud connection. Mutually exclusive with "
            "persist_directory and host."
        ),
    )
    CLIENT_SETTINGS: ClassVar[ResourceOption[Settings]] = ResourceOption(
        "client_settings",
        Settings,
        description="ChromaDB client settings for advanced configuration.",
    )
    TENANT: ClassVar[ResourceOption[str]] = ResourceOption(
        "tenant",
        str,
        default="default_tenant",
        constraint=NonBlank(),
        description="ChromaDB tenant for multi-tenancy support.",
    )
    DATABASE: ClassVar[ResourceOption[str]] = ResourceOption(
        "database",
        str,
        default="default_database",
        constraint=NonBlank(),
        description="ChromaDB database name.",
    )
    COLLECTION: ClassVar[ResourceOption[str]] = ResourceOption(
        "collection",
        str,
        default=DEFAULT_COLLECTION,
        constraint=NonBlank(),
        description="Default collection used when a caller does not specify one.",
    )
    COLLECTION_METADATA: ClassVar[ResourceOption[dict]] = ResourceOption(
        "collection_metadata",
        dict,
        default={},
        description="Metadata attached when auto-creating a collection.",
    )
    AUTO_CREATE_COLLECTION: ClassVar[ResourceOption[bool]] = ResourceOption(
        "auto_create_collection",
        bool,
        default=True,
        description=(
            "Whether read and write paths auto-create the collection when it "
            "is missing."
        ),
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Convert and validate ChromaDB initialization arguments."""
        remaining, parsed_settings = _extract_client_settings(arguments)
        super().__init__(remaining)
        self._values[self.CLIENT_SETTINGS] = parsed_settings
        modes = [
            option.get_key()
            for option in (self.API_KEY, self.HOST, self.PERSIST_DIRECTORY)
            if self.get(option) is not None
        ]
        if len(modes) > 1:
            joined = ", ".join(modes)
            err_msg = (
                f"Conflicting Chroma client modes ({joined}): "
                "specify at most one of api_key, host, or persist_directory."
            )
            raise ValueError(err_msg)
        if self.PORT.get_key() in arguments and self.get(self.HOST) is None:
            err_msg = "port requires host to be set."
            raise ValueError(err_msg)


def _extract_client_settings(
    arguments: Mapping[str, Any],
) -> tuple[Mapping[str, Any], Settings | None]:
    """Validate and extract ``client_settings`` before Pydantic v2 validation.

    ChromaDB 1.0.x defines ``Settings`` on Pydantic v1; passing a v1 ``Settings``
    instance or mapping through Pydantic v2 model validation raises ``TypeError``.
    """
    key = ChromaVectorStoreConfiguration.CLIENT_SETTINGS.get_key()
    if key not in arguments:
        return arguments, None
    raw = arguments[key]
    remaining = {k: v for k, v in arguments.items() if k != key}
    if raw is None:
        return remaining, None
    if isinstance(raw, Settings):
        return remaining, raw
    if isinstance(raw, Mapping):
        try:
            settings = Settings(**raw)
        except (TypeError, ValueError):
            err_msg = f"{key}: invalid ChromaDB Settings mapping."
            raise ValueError(err_msg) from None
        return remaining, settings
    err_msg = f"{key}: expected a ChromaDB Settings instance or mapping."
    raise ValueError(err_msg)


class ChromaVectorStore(CollectionManageableVectorStore):
    """ChromaDB vector store that handles connection and semantic search.

    Visit https://docs.trychroma.com/ for ChromaDB documentation.

    Supports four mutually exclusive client modes:
    - In-memory: No mode option set (default)
    - Persistent: Provide ``persist_directory``
    - Server: Provide ``host`` (and optionally ``port``)
    - Cloud: Provide ``api_key`` for Chroma Cloud
    """

    _store_configuration = ChromaVectorStoreConfiguration

    # Connection configuration
    persist_directory: str | None = None
    host: str | None = None
    port: int = _store_configuration.PORT.get_default_value()
    api_key: str | None = None
    # Validated as ``chromadb.config.Settings | None`` by
    # ``ChromaVectorStoreConfiguration``; typed as ``Any`` here because
    # ChromaDB 1.0.x defines ``Settings`` on Pydantic v1.
    client_settings: Any = None
    tenant: str = _store_configuration.TENANT.get_default_value()
    database: str = _store_configuration.DATABASE.get_default_value()

    # Collection configuration
    collection: str = _store_configuration.COLLECTION.get_default_value()
    collection_metadata: Dict[str, Any] = Field(
        default_factory=_store_configuration.COLLECTION_METADATA.get_default_value,
    )
    auto_create_collection: bool = (
        _store_configuration.AUTO_CREATE_COLLECTION.get_default_value()
    )

    __client: ChromaClient | None = None

    # -------------------------------------------------------------------------
    # Client / setup kwargs
    # -------------------------------------------------------------------------
    @property
    def client(self) -> ChromaClient:
        """Return the ChromaDB client, creating it lazily."""
        if self.__client is not None:
            return self.__client

        with _CHROMA_CLIENT_CREATION_LOCK:
            if self.__client is not None:
                return self.__client

            if self.api_key is not None:
                self.__client = CloudClient(
                    tenant=self.tenant,
                    database=self.database,
                    api_key=self.api_key,
                    settings=self.client_settings,
                )
            elif self.host is not None:
                self.__client = chromadb.HttpClient(
                    host=self.host,
                    port=self.port,
                    settings=self.client_settings,
                    tenant=self.tenant,
                    database=self.database,
                )
            elif self.persist_directory is not None:
                self.__client = chromadb.PersistentClient(
                    path=self.persist_directory,
                    settings=self.client_settings,
                    tenant=self.tenant,
                    database=self.database,
                )
            else:
                self.__client = chromadb.EphemeralClient(
                    settings=self.client_settings,
                    tenant=self.tenant,
                    database=self.database,
                )
        return self.__client

    @property
    @override
    def default_collection(self) -> str:
        return self.collection

    @property
    @override
    def store_kwargs(self) -> Dict[str, Any]:
        return {
            "collection": self.collection,
            "collection_metadata": self.collection_metadata,
            "auto_create_collection": self.auto_create_collection,
        }

    # -------------------------------------------------------------------------
    # Collection management
    # -------------------------------------------------------------------------
    @override
    def create_collection_if_not_exists(self, name: str, **kwargs: Any) -> None:
        """Chroma accepts ``metadata`` (``Dict[str, Any] | None``)."""
        metadata = kwargs.get("metadata")
        self.client.get_or_create_collection(name=name, metadata=metadata)

    @override
    def delete_collection(self, name: str) -> None:
        self.client.delete_collection(name=name)

    # -------------------------------------------------------------------------
    # Public CRUD
    # -------------------------------------------------------------------------
    @override
    def get(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        limit: int | None = 100,
        **kwargs: Any,
    ) -> List[Document]:
        if isinstance(ids, list) and not ids:
            return []
        if ids is not None:
            filters = None
            limit = None
        results = self.client.get_collection(collection_name or self.collection).get(
            ids=ids,
            where=self._resolve_where(filters, kwargs),
            limit=limit,
            offset=kwargs.get("offset"),
            where_document=kwargs.get("where_document"),
        )
        return [
            Document(id=rid, content=content, metadata=dict(metadata))
            for rid, content, metadata in zip(
                results["ids"],
                results["documents"],
                results["metadatas"],
                strict=False,
            )
        ]

    @override
    def delete(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        if isinstance(ids, list) and not ids:
            return
        if ids is not None:
            filters = None
        where = self._resolve_where(filters, kwargs)
        where_document = kwargs.get("where_document")
        collection = self.client.get_collection(collection_name or self.collection)

        if ids is None and where is None and where_document is None:
            # Explicit delete-all: ChromaDB forbids passing no selector.
            ids = collection.get(include=[]).get("ids")
            if not ids:
                return

        collection.delete(ids=ids, where=where, where_document=where_document)

    # -------------------------------------------------------------------------
    # Protected embedding hooks (pre-computed-embedding paths)
    # -------------------------------------------------------------------------
    @override
    def _add_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> List[str]:
        collection = self._resolve_collection(collection_name, kwargs)
        all_ids: List[str] = []
        for chunk in _chunk_documents(documents, _MAX_CHUNK_SIZE):
            ids = [doc.id or str(uuid.uuid4()) for doc in chunk]
            collection.add(
                ids=ids,
                documents=[doc.content for doc in chunk],
                embeddings=[doc.embedding for doc in chunk],
                metadatas=[doc.metadata for doc in chunk],
            )
            all_ids.extend(ids)
        return all_ids

    @override
    def _update_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> None:
        collection = self.client.get_collection(collection_name or self.collection)
        collection.update(
            ids=[doc.id for doc in documents],
            documents=[doc.content for doc in documents],
            embeddings=[doc.embedding for doc in documents],
            metadatas=[doc.metadata for doc in documents],
        )

    @override
    def _query_embedding(
        self,
        embedding: List[float],
        limit: int = 10,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> List[Document]:
        collection = self._resolve_collection(collection_name, kwargs)
        results = collection.query(
            query_embeddings=[embedding],
            n_results=limit,
            where=self._resolve_where(filters, kwargs),
            include=["documents", "metadatas", "distances"],
        )
        return _parse_query_results(results, _chroma_score(collection))

    # -------------------------------------------------------------------------
    # Internal helpers
    # -------------------------------------------------------------------------
    def _resolve_where(
        self, filters: Dict[str, Any] | None, kwargs: Dict[str, Any]
    ) -> Dict[str, Any] | None:
        """Pick the final ChromaDB ``where`` clause.

        Preference: the unified-DSL ``filters`` argument (translated), falling
        back to ``kwargs["where"]`` for callers already speaking ChromaDB's
        native dialect.
        """
        if filters is not None:
            return _translate_filters_to_chroma_where(filters)
        return kwargs.get("where")

    def _resolve_collection(
        self, collection_name: str | None, kwargs: Dict[str, Any]
    ) -> Any:
        """Return the ChromaDB collection object for an add / query path.

        Honours the ``auto_create_collection`` flag (either on this store or
        overridden via kwargs) and attaches ``collection_metadata`` only when
        creating.
        """
        name = collection_name or self.collection
        create = kwargs.get("auto_create_collection", self.auto_create_collection)
        if not create:
            return self.client.get_collection(name=name)
        # ChromaDB rejects empty metadata dicts — pass None instead.
        metadata = kwargs.get("collection_metadata", self.collection_metadata) or None
        return self.client.get_or_create_collection(name=name, metadata=metadata)


# =============================================================================
# Module-level helpers
# =============================================================================
def _chunk_documents(
    docs: List[Document], max_chunk_size: int
) -> Generator[List[Document], None, None]:
    """Yield successive ``max_chunk_size``-sized slices of ``docs``."""
    for i in range(0, len(docs), max_chunk_size):
        yield docs[i : i + max_chunk_size]


def _chroma_score(
    collection: chromadb.Collection,
) -> Callable[[float | None], float | None]:
    """Select the conversion once for all distances from this collection."""
    config = collection.configuration
    index = config.get("hnsw") or config.get("spann") or {}
    space = index.get("space") or (collection.metadata or {}).get("hnsw:space", "l2")
    if space == "l2":
        return _reciprocal_of_one_plus
    if space in ("cosine", "ip"):
        return _one_minus
    return _no_score


def _parse_query_results(
    results: Dict[str, Any], to_score: Callable[[float | None], float | None]
) -> List[Document]:
    """Read the single query vector's hits in Chroma's returned order."""
    if not (results.get("documents") and results["documents"][0]):
        return []

    contents = results["documents"][0]
    ids = results["ids"][0] if results.get("ids") else [None] * len(contents)
    metadatas = (
        results["metadatas"][0]
        if results.get("metadatas") and results["metadatas"][0]
        else [{}] * len(contents)
    )
    distances = (
        results["distances"][0]
        if results.get("distances") and results["distances"][0]
        else [None] * len(contents)
    )
    return [
        Document(id=rid, content=content, metadata=meta or {}, score=to_score(distance))
        for rid, content, meta, distance in zip(
            ids,
            contents,
            metadatas,
            distances,
            strict=False,
        )
    ]


def _translate_filters_to_chroma_where(
    filters: Dict[str, Any] | None,
) -> Dict[str, Any] | None:
    """Translate the flink-agents unified filter DSL to ChromaDB's ``where``.

    The unified DSL is equality-only (see :class:`BaseVectorStore`). The
    only rewrite needed is wrapping multi-key dicts in ``$and`` —
    ChromaDB rejects ``{"k1": v1, "k2": v2}`` as a single ``where``
    clause. Anything that looks like an operator form (``$``-prefixed
    key or a dict value) is out-of-spec and rejected up front; callers
    needing ChromaDB's native operators should pass a native ``where``
    dict through ``**kwargs`` instead.
    """
    if not filters:
        return None
    for key, value in filters.items():
        if key.startswith("$") or isinstance(value, dict):
            err_msg = (
                "The unified filter DSL only supports equality shorthand "
                '(e.g. {"field": value}). For ChromaDB-native operators '
                "such as $and/$or/$gt/$in, pass a raw `where` dict via "
                "**kwargs instead of `filters`."
            )
            raise NotImplementedError(err_msg)
    if len(filters) > 1:
        return {"$and": [{k: v} for k, v in filters.items()]}
    return filters
