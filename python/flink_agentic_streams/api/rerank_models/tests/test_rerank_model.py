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
from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.chat_message import TextBlock
from flink_agentic_streams.api.rerank_models.rerank_model import (
    BaseRerankModelConnection,
    BaseRerankModelSetup,
    BaseRerankModelSetupConfiguration,
    RerankHit,
    RerankResult,
)
from flink_agentic_streams.api.resource import ResourceContext, ResourceType


def test_rerank_result_json_roundtrip_keeps_the_document() -> None:
    result = RerankResult(
        results=[RerankHit(index=1, relevance_score=0.5, document=TextBlock(text="b"))],
        usage={"total_tokens": 3},
        request_id="req-1",
    )

    restored = RerankResult.model_validate(result.model_dump(mode="json"))

    assert restored == result
    assert restored.results[0].document == TextBlock(text="b")
    assert ResourceType.RERANK_MODEL.value == "rerank_model"


def test_rerank_setup_options() -> None:
    arguments = {"connection": "server", "model": "ranker"}
    configuration = BaseRerankModelSetupConfiguration.from_arguments(arguments)
    assert configuration.get(BaseRerankModelSetupConfiguration.CONNECTION) == "server"
    assert configuration.get(BaseRerankModelSetupConfiguration.MODEL) == "ranker"
    for key in arguments:
        with pytest.raises(ValueError, match=key):
            BaseRerankModelSetupConfiguration.from_arguments(
                {k: v for k, v in arguments.items() if k != key}
            )
        for invalid in (None, 42, " "):
            with pytest.raises(ValueError, match=key):
                BaseRerankModelSetupConfiguration.from_arguments(
                    {**arguments, key: invalid}
                )
    with pytest.raises(ValueError, match="api_key"):
        BaseRerankModelSetupConfiguration.from_arguments(
            {**arguments, "api_key": "misplaced"}
        )


def test_base_rerank_model_rejects_blank_names() -> None:
    for blank in ("", "   "):
        with pytest.raises(ValueError, match="non-blank"):
            BaseRerankModelSetup(connection="server", model=blank)
        with pytest.raises(ValueError, match="connection"):
            BaseRerankModelSetup(connection=blank, model="ranker")


def test_setup_delegates_effective_parameters_to_connection() -> None:
    class _Setup(BaseRerankModelSetup):
        @property
        def model_kwargs(self) -> dict[str, object]:
            return {"instruct": "rank", "top_n": 3, "fps": 1}

    context = Mock(spec=ResourceContext)
    connection = Mock(spec=BaseRerankModelConnection)
    context.get_resource.return_value = connection
    setup = _Setup(connection="server", model="ranker", resource_context=context)
    setup.open()
    query = TextBlock(text="query")
    docs = [TextBlock(text="candidate")]
    with pytest.raises(ValueError, match="model"):
        setup.rerank(query, docs, model_parameters={"model": "other"})
    connection.rerank.assert_not_called()
    params = {"top_n": 2, "fps": 5, "return_documents": True}
    result = setup.rerank(
        query, docs, top_n=1, return_documents=False, model_parameters=params, timeout=3
    )
    assert result is connection.rerank.return_value
    connection.rerank.assert_called_once_with(
        query,
        docs,
        model="ranker",
        model_parameters={
            "instruct": "rank",
            "top_n": 1,
            "fps": 5,
            "return_documents": False,
        },
        timeout=3,
    )
    assert params["top_n"] == 2
