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
import json
from collections.abc import Callable, Iterator
from contextlib import ExitStack
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock

import httpx
import pytest
from pydantic import ValidationError

from flink_agentic_streams.api.chat_message import (
    AudioBlock,
    ImageBlock,
    TextBlock,
    UnsupportedContentBlockError,
    VideoBlock,
)
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.integrations.common.dashscope.tests.http_fixture import (
    record_dashscope_requests as record_dashscope_requests,
)
from flink_agentic_streams.integrations.rerank_models.dashscope_rerank_model import (
    DashScopeRerankModelConnection,
    DashScopeRerankModelSetup,
)

_PATH = "/services/rerank/text-rerank/text-rerank"


@pytest.fixture
def model_factory() -> Iterator[Callable[..., DashScopeRerankModelSetup]]:
    with ExitStack() as resources:

        def create(
            *, client_options: dict[str, Any] | None = None, **overrides: Any
        ) -> DashScopeRerankModelSetup:
            connection = DashScopeRerankModelConnection(
                api_key="sk-test", workspace="ws-1", **(client_options or {})
            )
            resources.callback(connection.close)
            connection.open()
            context = Mock(spec=ResourceContext)
            context.get_resource.return_value = connection
            model = DashScopeRerankModelSetup(
                connection="server",
                resource_context=context,
                **{"model": "qwen3-rerank", **overrides},
            )
            resources.callback(model.close)
            model.open()
            return model

        yield create


def _ranked(*indexes: int) -> dict[str, Any]:
    return {
        "request_id": "req-1",
        "usage": {"total_tokens": 12},
        "output": {
            "results": [
                {"index": index, "relevance_score": 1 - index / 10} for index in indexes
            ]
        },
    }


def test_text_rerank_sends_query_documents_and_options(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    requests, responses = http_calls
    responses.append(httpx.Response(200, json=_ranked(1, 0)))
    model = model_factory(top_n=5, fps=0.5)

    result = model.rerank(
        TextBlock(text="What is a text reranking model?"),
        [
            TextBlock(text="Quantum computing studies computation with qubits."),
            TextBlock(text="A reranking model orders passages by relevance."),
        ],
        top_n=2,
        return_documents=False,
        model_parameters={"instruct": "Retrieve semantically similar text."},
    )

    (request,) = requests
    body = json.loads(request.content)
    assert request.method == "POST"
    assert str(request.url).endswith(_PATH)
    assert body["model"] == "qwen3-rerank"
    assert body["input"] == {
        "query": "What is a text reranking model?",
        "documents": [
            "Quantum computing studies computation with qubits.",
            "A reranking model orders passages by relevance.",
        ],
    }
    assert body["parameters"] == {
        "fps": 0.5,
        "top_n": 2,
        "return_documents": False,
        "instruct": "Retrieve semantically similar text.",
    }
    assert [hit.index for hit in result.results] == [1, 0]
    assert result.results[0].document is None
    assert result.usage == {"total_tokens": 12}
    assert result.request_id == "req-1"


def test_configured_options_are_used_when_the_call_omits_them(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    requests, responses = http_calls
    responses.append(httpx.Response(200, json=_ranked(0)))

    model_factory(top_n=1, instruct="answer").rerank(
        TextBlock(text="query"),
        [TextBlock(text="document")],
    )

    body = json.loads(requests[0].content)
    assert body["parameters"]["top_n"] == 1
    assert body["parameters"]["instruct"] == "answer"


def test_declared_options_reach_sdk_after_merging_overrides(
    model_factory: Callable[..., DashScopeRerankModelSetup], http_calls
) -> None:
    requests, responses = http_calls
    responses.extend(
        [
            httpx.Response(429, json={"code": "Throttling", "message": "busy"}),
            httpx.Response(200, json=_ranked(0)),
        ]
    )
    overrides = {"top_n": "1", "return_documents": "false", "model": "qwen3-vl-rerank"}
    model = model_factory(
        client_options={"timeout": "3.5", "max_retries": "1"},
        top_n=0,
        additional_kwargs=overrides,
    )
    model.rerank(TextBlock(text="query"), [TextBlock(text="document")])

    assert len(requests) == 2
    assert requests[1].extensions["timeout"]["read"] == 3.5
    body = json.loads(requests[1].content)
    assert body["model"] == model.model == "qwen3-vl-rerank"
    assert model.model_kwargs["model"] == model.model
    assert model.additional_kwargs == {}
    assert body["parameters"] == {"top_n": 1, "return_documents": False}
    assert overrides == {
        "top_n": "1",
        "return_documents": "false",
        "model": "qwen3-vl-rerank",
    }


def test_multimodal_documents_use_rerank_create(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    requests, responses = http_calls
    responses.append(httpx.Response(200, json=_ranked(2, 0)))
    image = ImageBlock.from_url("image/png", "https://example.test/query.png")
    video = VideoBlock.from_url("video/mp4", "https://example.test/clip.mp4")
    picture = ImageBlock.from_base64("image/jpeg", "YQ==")

    documents = [TextBlock(text="Caption of the reference picture."), picture, video]
    result = model_factory(model="qwen3-vl-rerank").rerank(
        image,
        documents,
        return_documents=True,
        model_parameters={"fps": 0.25},
    )

    body = json.loads(requests[0].content)
    assert str(requests[0].url).endswith(_PATH)
    assert body["model"] == "qwen3-vl-rerank"
    assert body["input"]["query"] == {"image": "https://example.test/query.png"}
    assert body["input"]["documents"] == [
        {"text": "Caption of the reference picture."},
        {"image": "data:image/jpeg;base64,YQ=="},
        {"video": "https://example.test/clip.mp4"},
    ]
    assert body["parameters"] == {"return_documents": True, "fps": 0.25}
    assert [hit.index for hit in result.results] == [2, 0]
    assert result.results[0].document is documents[2]
    assert result.results[1].document is documents[0]


def test_text_query_is_an_object_when_a_document_is_media(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    requests, responses = http_calls
    responses.append(httpx.Response(200, json=_ranked(0)))

    model_factory(model="qwen3-vl-rerank").rerank(
        TextBlock(text="What is a text reranking model?"),
        [
            TextBlock(text="A reranking model orders passages by relevance."),
            ImageBlock.from_url("image/png", "https://example.test/picture.png"),
        ],
    )

    body = json.loads(requests[0].content)
    assert body["input"]["query"] == {"text": "What is a text reranking model?"}
    assert body["input"]["documents"] == [
        {"text": "A reranking model orders passages by relevance."},
        {"image": "https://example.test/picture.png"},
    ]


def test_video_base64_is_rejected(
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    with pytest.raises(UnsupportedContentBlockError, match="http or https"):
        model_factory(model="qwen3-vl-rerank").rerank(
            TextBlock(text="query"),
            [VideoBlock.from_base64("video/mp4", "YQ==")],
        )


def test_audio_document_is_rejected(
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    with pytest.raises(UnsupportedContentBlockError):
        model_factory().rerank(
            TextBlock(text="query"),
            [AudioBlock.from_url("audio/mpeg", "https://example.test/a.mp3")],
        )


def test_empty_documents_are_rejected(
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    with pytest.raises(ValueError, match="at least one document"):
        model_factory().rerank(TextBlock(text="query"), [])


def test_connection_resolves_api_key_before_the_first_request(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("DASHSCOPE_API_KEY", raising=False)
    with pytest.raises(ValueError, match="DASHSCOPE_API_KEY"):
        DashScopeRerankModelConnection()

    monkeypatch.setenv("DASHSCOPE_API_KEY", "sk-env")
    connection = DashScopeRerankModelConnection(api_key=None, workspace="ws-1")
    try:
        monkeypatch.setenv("DASHSCOPE_API_KEY", "changed-after-construction")
        connection.open()
        assert connection._sdk_client.config.api_key == "sk-env"
    finally:
        connection.close()


@pytest.mark.parametrize(
    "extra",
    [
        {"parameters": {"top_n": 1}},
        {"model_parameters": {"top_n": 1}},
        {"req_timeout": 10},
        {"api_key": "misplaced"},
    ],
)
def test_extra_configuration_fields_are_rejected(extra: dict[str, Any]) -> None:
    with pytest.raises(ValueError, match="Extra inputs are not permitted"):
        DashScopeRerankModelSetup(model="qwen3-rerank", connection="server", **extra)


def test_additional_kwargs_shallow_copy_and_model_kwargs_precedence() -> None:
    configured: dict[str, Any] = {"top_n": 3, "instruct": "override"}
    model = DashScopeRerankModelSetup(
        model="qwen3-rerank",
        connection="server",
        top_n=5,
        return_documents=True,
        instruct="original",
        fps=0.5,
        additional_kwargs=configured,
    )
    configured["top_n"] = 99
    configured["extra"] = "added"
    assert model.top_n == 3
    assert model.instruct == "override"
    assert model.additional_kwargs == {}
    assert model.model_kwargs == {
        "model": "qwen3-rerank",
        "top_n": 3,
        "return_documents": True,
        "instruct": "override",
        "fps": 0.5,
    }

    defaulted = DashScopeRerankModelSetup(
        model="qwen3-rerank",
        connection="server",
        additional_kwargs=None,  # type: ignore[arg-type]
    )
    assert defaulted.additional_kwargs == {}
    with pytest.raises(ValidationError):
        DashScopeRerankModelSetup(
            model="qwen3-rerank",
            connection="server",
            additional_kwargs="bad",  # type: ignore[arg-type]
        )


def test_connection_creates_one_client_in_open(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    client = Mock()
    client.rerank.create.return_value = SimpleNamespace(
        results=[], usage=None, request_id=None
    )
    create_client = Mock(return_value=client)
    monkeypatch.setattr(
        "flink_agentic_streams.integrations.common.dashscope.utils.create_client",
        create_client,
    )
    connection = DashScopeRerankModelConnection(api_key="sk-test")
    context = Mock(spec=ResourceContext)
    context.get_resource.return_value = connection
    model = DashScopeRerankModelSetup(
        connection="server", model="qwen3-rerank", resource_context=context
    )
    query = TextBlock(text="query")
    documents = [TextBlock(text="document")]

    with pytest.raises(RuntimeError, match="Call open"):
        model.rerank(query, documents)
    create_client.assert_not_called()
    connection.open()
    connection.open()
    model.open()
    model.open()
    context.get_resource.assert_called_once_with(
        "server", ResourceType.RERANK_MODEL_CONNECTION
    )
    create_client.assert_called_once()
    client.rerank.create.assert_not_called()
    assert model.rerank(query, documents).results == []
    create_client.assert_called_once()
    model.close()
    model.close()
    client.close.assert_not_called()
    with pytest.raises(RuntimeError, match=r"Call open\(\)"):
        model.rerank(query, documents)
    model.open()
    assert model.rerank(query, documents).results == []
    assert client.rerank.create.call_count == 2
    connection.close()
    connection.close()
    client.close.assert_called_once_with()
    create_client.assert_called_once()
    assert not hasattr(connection, "_sdk_client")


def test_setup_rejects_an_incompatible_connection() -> None:
    context = Mock(spec=ResourceContext)
    context.get_resource.return_value = object()
    setup = DashScopeRerankModelSetup(
        connection="server", model="rank", resource_context=context
    )
    with pytest.raises(TypeError, match="DashScopeRerankModelConnection"):
        setup.open()


@pytest.mark.parametrize("index", [-1, 2])
@pytest.mark.parametrize("return_documents", [False, True])
def test_out_of_range_response_index_is_rejected(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
    index: int,
    return_documents: bool,
) -> None:
    _, responses = http_calls
    responses.append(httpx.Response(200, json=_ranked(index)))

    with pytest.raises(ValueError, match=f"document index {index}.*2 documents"):
        model_factory().rerank(
            TextBlock(text="query"),
            [TextBlock(text="first"), TextBlock(text="second")],
            return_documents=return_documents,
        )


@pytest.mark.parametrize("timeout", [0, -1.0, float("nan"), float("inf")])
def test_configured_timeout_must_be_positive_and_finite(
    timeout: float,
) -> None:
    with pytest.raises(ValueError):
        DashScopeRerankModelConnection(
            api_key="sk-test",
            timeout=timeout,
        )


@pytest.mark.parametrize(
    ("timeout", "error_type", "pattern"),
    [
        (0, ValueError, "greater than 0"),
        (-1.0, ValueError, "greater than 0"),
        (float("nan"), ValueError, "must be finite"),
        (float("inf"), ValueError, "must be finite"),
        (True, TypeError, "positive finite number"),
    ],
)
def test_rerank_rejects_invalid_timeout_before_request(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
    timeout: Any,
    error_type: type[Exception],
    pattern: str,
) -> None:
    requests, _ = http_calls

    with pytest.raises(error_type, match=pattern):
        model_factory().rerank(
            TextBlock(text="query"),
            [TextBlock(text="document")],
            timeout=timeout,
        )

    assert requests == []


def test_rerank_rejects_unexpected_kwargs_outside_model_parameters(
    model_factory: Callable[..., DashScopeRerankModelSetup],
) -> None:
    with pytest.raises(TypeError, match="unexpected keyword argument 'fps'"):
        model_factory().rerank(
            TextBlock(text="query"),
            [TextBlock(text="document")],
            fps=0.25,  # type: ignore[call-arg]
        )


@pytest.mark.parametrize(
    ("call_top_n", "call_parameters", "expected_top_n"),
    [
        (None, None, 5),
        (None, {"top_n": 3}, 3),
        (2, {"top_n": 3}, 2),
    ],
)
def test_rerank_parameter_precedence(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
    call_top_n: int | None,
    call_parameters: dict[str, Any] | None,
    expected_top_n: int,
) -> None:
    requests, responses = http_calls
    responses.append(httpx.Response(200, json=_ranked(0)))
    model = model_factory(top_n=5)

    model.rerank(
        TextBlock(text="query"),
        [TextBlock(text="document")],
        top_n=call_top_n,
        model_parameters=call_parameters,
    )

    body = json.loads(requests[0].content)
    assert body["parameters"]["top_n"] == expected_top_n


@pytest.mark.parametrize(
    "bad_url",
    ["file:///etc/passwd", "/etc/passwd", "oss://dashscope-instant/a.png"],
)
def test_disallowed_media_url_schemes_are_rejected_before_request(
    http_calls: tuple[list[httpx.Request], list[httpx.Response]],
    model_factory: Callable[..., DashScopeRerankModelSetup],
    bad_url: str,
) -> None:
    requests, _ = http_calls
    model = model_factory(model="qwen3-vl-rerank")
    bad_image = ImageBlock.from_url("image/png", bad_url)
    bad_video = VideoBlock.from_url("video/mp4", bad_url)

    with pytest.raises(UnsupportedContentBlockError):
        model.rerank(bad_image, [TextBlock(text="doc")])
    with pytest.raises(UnsupportedContentBlockError):
        model.rerank(TextBlock(text="query"), [bad_image])
    with pytest.raises(UnsupportedContentBlockError):
        model.rerank(TextBlock(text="query"), [bad_video])

    assert requests == []
