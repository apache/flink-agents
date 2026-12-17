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

from unittest.mock import Mock

import pytest

from flink_agents.api.resource import ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.plan.resource.java.java_vector_store import JavaVectorStore


@pytest.fixture
def resource() -> Mock:
    store = Mock()
    store.getDefaultCollection.return_value = None
    store.getEmbeddingModelName.return_value = None
    store.get.return_value = []
    return store


@pytest.mark.parametrize("arguments", [{}, {"embedding_model": None}])
def test_no_model_skips_lookup(resource: Mock, arguments: dict) -> None:
    context = Mock(spec=ResourceContext)
    store = JavaVectorStore(resource, Mock(), resource_context=context, **arguments)

    store.open()

    assert store.embedding_model is None
    context.get_resource.assert_not_called()
    resource.open.assert_not_called()


def test_java_defaults_survive_open_and_collection_override(resource: Mock) -> None:
    resource.getDefaultCollection.return_value = "articles"
    resource.getEmbeddingModelName.return_value = "emb"
    context = Mock(spec=ResourceContext)
    store = JavaVectorStore(resource, Mock(), resource_context=context, index="backup")

    store.open()
    store.get(collection_name="other")

    context.get_resource.assert_called_once_with("emb", ResourceType.EMBEDDING_MODEL)
    assert store.embedding_model is context.get_resource.return_value
    resource.get.assert_called_once_with(None, "other", None, 100, {})
    assert store.collection == "articles"
    resource.open.assert_not_called()


def test_ids_override_filters_and_limit(resource: Mock) -> None:
    store = JavaVectorStore(resource, Mock())
    filters = {"category": "a"}

    store.get(ids=["a", "b"], collection_name="docs", filters=filters, limit=1)
    store.delete(ids="b", collection_name="docs", filters=filters)

    resource.get.assert_called_once_with(["a", "b"], "docs", None, None, {})
    resource.delete.assert_called_once_with(["b"], "docs", None, {})


def test_empty_ids_skip_java_store(resource: Mock) -> None:
    store = JavaVectorStore(resource, Mock())
    filters = {"category": "a"}

    assert store.get(ids=[], filters=filters) == []
    store.delete(ids=[], filters=filters)

    resource.get.assert_not_called()
    resource.delete.assert_not_called()


def test_omitted_ids_forward_filters_and_limit(resource: Mock) -> None:
    store = JavaVectorStore(resource, Mock())
    filters = {"category": "a"}

    store.get(filters=filters, limit=1)
    store.delete(filters=filters)

    resource.get.assert_called_once_with(None, None, filters, 1, {})
    resource.delete.assert_called_once_with(None, None, filters, {})
