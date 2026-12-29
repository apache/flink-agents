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
#################################################################################
"""Tests for the limit validation of :class:`VectorStoreQuery`."""

from __future__ import annotations

import pytest
from pydantic import ValidationError

from flink_agentic_streams.api.vector_stores.vector_store import (
    Document,
    VectorStoreQuery,
    VectorStoreQueryResult,
)


def test_negative_limit_rejected() -> None:
    with pytest.raises(ValidationError, match="limit"):
        VectorStoreQuery(query_text="flink", limit=-1)


def test_zero_limit_rejected() -> None:
    with pytest.raises(ValidationError, match="limit"):
        VectorStoreQuery(query_text="flink", limit=0)


def test_positive_limits_accepted() -> None:
    assert VectorStoreQuery(query_text="flink", limit=5).limit == 5


def test_default_limit_unchanged() -> None:
    assert VectorStoreQuery(query_text="flink").limit == 10


@pytest.mark.parametrize("value", [float("inf"), float("-inf"), float("nan")])
def test_unusable_score_is_absent_in_query_result(value: float) -> None:
    assert Document(content="hit", score=value).score is None
    hit = Document(content="hit").model_copy(update={"score": value})
    assert VectorStoreQueryResult(documents=[hit]).documents[0].score is None
