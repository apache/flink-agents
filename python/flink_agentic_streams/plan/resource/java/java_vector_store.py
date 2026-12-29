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

from typing import Any, Dict, List

from typing_extensions import override

from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetup,
)
from flink_agentic_streams.api.vector_stores.vector_store import (
    BaseVectorStore,
    BaseVectorStoreConfiguration,
    CollectionManageableVectorStore,
    Document,
    _maybe_cast_to_list,
)
from flink_agentic_streams.plan.resource.java.conversions import from_java_document
from flink_agentic_streams.plan.resource.java.java_embedding_model import (
    JavaEmbeddingModelSetup,
)
from flink_agentic_streams.plan.resource.java.java_resource_adapter import (
    JavaResourceAdapter,
)


class _JavaVectorStoreConfiguration(BaseVectorStoreConfiguration):
    """The only shared input is the model already bound to the Java store."""


class JavaVectorStore(BaseVectorStore):
    """Wrap a vector store already opened by the Java resource cache."""

    _store_configuration = _JavaVectorStoreConfiguration
    _j_resource: Any
    _j_resource_adapter: JavaResourceAdapter

    def __init__(
        self, j_resource: Any, j_resource_adapter: JavaResourceAdapter, **kwargs: Any
    ) -> None:
        """Keep the model selected in the scope that owns the Java store."""
        model = j_resource_adapter.getVectorStoreEmbeddingModel(j_resource)
        if model is not None and not isinstance(model, BaseEmbeddingModelSetup):
            model = JavaEmbeddingModelSetup(model, j_resource_adapter)
        super().__init__(
            embedding_model=model, resource_context=kwargs.get("resource_context")
        )

        self._j_resource = j_resource
        self._j_resource_adapter = j_resource_adapter

    @override
    def set_metric_group(self, metric_group: Any) -> None:
        super().set_metric_group(metric_group)
        self._j_resource_adapter.set_metric_group(self._j_resource, metric_group)

    @property
    @override
    def store_kwargs(self) -> Dict[str, Any]:
        return {}

    @override
    def get(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        limit: int | None = 100,
        **kwargs: Any,
    ) -> List[Document]:
        ids = _maybe_cast_to_list(ids)
        if ids is not None:
            if not ids:
                return []
            filters = None
            limit = None
        j_documents = self._j_resource.get(ids, collection_name, filters, limit, kwargs)
        return [from_java_document(j_document) for j_document in j_documents]

    @override
    def delete(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        ids = _maybe_cast_to_list(ids)
        if ids is not None:
            if not ids:
                return
            filters = None
        self._j_resource.delete(ids, collection_name, filters, kwargs)

    @override
    def _add_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> List[str]:
        j_documents = [
            _to_j_document(self._j_resource_adapter, doc) for doc in documents
        ]
        return self._j_resource.addEmbedding(j_documents, collection_name, kwargs)

    @override
    def _query_embedding(
        self,
        embedding: list[float],
        limit: int = 10,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> list[Document]:
        # Pemja's Python -> Java float[] converter goes through
        # JcpPyTuple_AsJObject, which uses PyTuple_Size / PyTuple_GetItem.
        # Those APIs only work on actual tuples; passing a list (or numpy
        # array) leads to a JVM segfault inside jni_GetFloatArrayElements.
        # Coerce to tuple here.
        j_documents = self._j_resource.queryEmbedding(
            tuple(embedding), limit, collection_name, filters, kwargs
        )
        return [from_java_document(j_document) for j_document in j_documents]

    @override
    def _update_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> None:
        j_documents = [
            _to_j_document(self._j_resource_adapter, doc) for doc in documents
        ]
        self._j_resource.updateEmbedding(j_documents, collection_name, kwargs)


class JavaCollectionManageableVectorStore(
    JavaVectorStore, CollectionManageableVectorStore
):
    """Expose collection operations supported by the underlying Java store."""

    @property
    @override
    def default_collection(self) -> str | None:
        return self._j_resource.getDefaultCollection()

    @override
    def create_collection_if_not_exists(self, name: str, **kwargs: Any) -> None:
        """Forward to the Java side, passing all kwargs through as a map; the Java
        ``createCollectionIfNotExists(name, kwargs)`` ignores keys it does not
        understand (e.g. ``metadata`` for backends that do not support it).
        """
        self._j_resource.createCollectionIfNotExists(name, kwargs)

    @override
    def delete_collection(self, name: str) -> None:
        self._j_resource.deleteCollection(name)


def _to_j_document(j_resource_adapter: JavaResourceAdapter, doc: Document) -> Any:
    """Convert a Python ``Document`` to a Java ``Document`` by passing the
    fields through to the Java adapter as primitives. This avoids the reverse
    Java→Python ``getAttr`` path, which crashes the JVM when the call
    originates from a thread that mem0 (or any other Python consumer) span up
    outside of Pemja's main interpreter thread state.
    """
    embedding = tuple(doc.embedding) if doc.embedding is not None else None
    return j_resource_adapter.fromPythonDocument(
        doc.content, doc.metadata, doc.id, embedding, doc.score
    )
