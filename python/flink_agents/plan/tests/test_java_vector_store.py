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
"""Document selection across the Python-to-Java vector store bridge."""

from unittest.mock import Mock

from flink_agents.plan.resource.java.java_vector_store import JavaVectorStore


def test_ids_override_filters_and_limit() -> None:
    resource = Mock()
    resource.get.return_value = []
    store = JavaVectorStore(resource, Mock())
    filters = {"category": "a"}

    store.get(ids=["a", "b"], collection_name="docs", filters=filters, limit=1)
    store.delete(ids="b", collection_name="docs", filters=filters)

    resource.get.assert_called_once_with(["a", "b"], "docs", None, None, {})
    resource.delete.assert_called_once_with(["b"], "docs", None, {})


def test_empty_ids_skip_java_store() -> None:
    resource = Mock()
    store = JavaVectorStore(resource, Mock())
    filters = {"category": "a"}

    assert store.get(ids=[], filters=filters) == []
    store.delete(ids=[], filters=filters)

    resource.get.assert_not_called()
    resource.delete.assert_not_called()


def test_omitted_ids_forward_filters_and_limit() -> None:
    resource = Mock()
    resource.get.return_value = []
    store = JavaVectorStore(resource, Mock())
    filters = {"category": "a"}

    store.get(filters=filters, limit=1)
    store.delete(filters=filters)

    resource.get.assert_called_once_with(None, None, filters, 1, {})
    resource.delete.assert_called_once_with(None, None, filters, {})
