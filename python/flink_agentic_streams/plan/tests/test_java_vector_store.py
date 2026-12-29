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
"""Java vector store initialization and document selection."""

from typing import Any
from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.resource import JavaResourceDescriptor, ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.vector_stores.vector_store import (
    CollectionManageableVectorStore,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource.java.java_vector_store import JavaVectorStore
from flink_agentic_streams.plan.resource_provider import JavaResourceProvider


def _store_without_model(resource: Mock, **kwargs: Any) -> JavaVectorStore:
    adapter = Mock()
    adapter.getVectorStoreEmbeddingModel.return_value = None
    return JavaVectorStore(resource, adapter, **kwargs)


@pytest.mark.parametrize("arguments", [{}, {"embedding_model": None}])
def test_no_model_skips_lookup(arguments: dict) -> None:
    resource = Mock()
    context = Mock(spec=ResourceContext)
    store = _store_without_model(resource, resource_context=context, **arguments)

    store.open()

    assert store.embedding_model is None
    context.get_resource.assert_not_called()
    resource.open.assert_not_called()


def test_store_keeps_the_model_bound_in_the_java_scope() -> None:
    resource = Mock()
    adapter = Mock()
    model = adapter.getVectorStoreEmbeddingModel.return_value
    model.getConnectionName.return_value = "parent-connection"
    model.getModel.return_value = "parent-model"
    context = Mock(spec=ResourceContext)

    store = JavaVectorStore(
        resource,
        adapter,
        resource_context=context,
        embedding_model="shared",
        index="docs",
    )
    store.open()

    adapter.getVectorStoreEmbeddingModel.assert_called_once_with(resource)
    assert store.embedding_model.connection == "parent-connection"
    assert store.embedding_model.model == "parent-model"
    context.get_resource.assert_not_called()
    model.open.assert_not_called()
    resource.open.assert_not_called()


def _provide_store(resource: Mock, *, manageable: bool) -> JavaVectorStore:
    adapter = Mock()
    adapter.getResource.return_value = resource
    adapter.getVectorStoreEmbeddingModel.return_value = None
    adapter.supportsCollectionManagement.return_value = manageable
    provider = JavaResourceProvider.get(
        "docs",
        JavaResourceDescriptor(clazz="example.Store", index="backup"),
        ResourceType.VECTOR_STORE,
    )
    provider.set_java_resource_adapter(adapter)
    store = provider.provide(Mock(spec=ResourceContext), AgentConfiguration())
    assert isinstance(store, JavaVectorStore)
    return store


@pytest.mark.parametrize("default", ["articles", None])
def test_management_does_not_require_a_default_collection(default: str | None) -> None:
    resource = Mock()
    resource.getDefaultCollection.return_value = default
    store = _provide_store(resource, manageable=True)

    assert isinstance(store, CollectionManageableVectorStore)
    resource.getDefaultCollection.assert_not_called()
    assert store.default_collection == default
    with pytest.raises(AttributeError):
        store.default_collection = "other"

    store.create_collection_if_not_exists("docs", dims=3)
    store.delete_collection("docs")
    resource.createCollectionIfNotExists.assert_called_once_with("docs", {"dims": 3})
    resource.deleteCollection.assert_called_once_with("docs")


def test_plain_store_does_not_expose_collection_management() -> None:
    resource = Mock(spec=["get"])
    resource.get.return_value = []
    store = _provide_store(resource, manageable=False)

    assert not isinstance(store, CollectionManageableVectorStore)
    assert not hasattr(store, "create_collection_if_not_exists")
    assert not hasattr(store, "delete_collection")
    assert store.get(ids="one") == []


def test_ids_override_filters_and_limit() -> None:
    resource = Mock()
    resource.get.return_value = []
    store = _store_without_model(resource)
    filters = {"category": "a"}

    store.get(ids=["a", "b"], collection_name="docs", filters=filters, limit=1)
    store.delete(ids="b", collection_name="docs", filters=filters)

    resource.get.assert_called_once_with(["a", "b"], "docs", None, None, {})
    resource.delete.assert_called_once_with(["b"], "docs", None, {})


def test_empty_ids_skip_java_store() -> None:
    resource = Mock()
    store = _store_without_model(resource)
    filters = {"category": "a"}

    assert store.get(ids=[], filters=filters) == []
    store.delete(ids=[], filters=filters)

    resource.get.assert_not_called()
    resource.delete.assert_not_called()


def test_omitted_ids_forward_filters_and_limit() -> None:
    resource = Mock()
    resource.get.return_value = []
    store = _store_without_model(resource)
    filters = {"category": "a"}

    store.get(filters=filters, limit=1)
    store.delete(filters=filters)

    resource.get.assert_called_once_with(None, None, filters, 1, {})
    resource.delete.assert_called_once_with(None, None, filters, {})
