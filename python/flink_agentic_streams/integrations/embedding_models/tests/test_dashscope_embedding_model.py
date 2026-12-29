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
import json
import os
from collections.abc import Iterator
from pathlib import Path
from types import MappingProxyType
from unittest.mock import MagicMock

import httpx
import pytest
from dashscope.errors import DashScopeError

from flink_agentic_streams.api.chat_message import (
    ImageBlock,
    TextBlock,
    UnsupportedContentBlockError,
    VideoBlock,
)
from flink_agentic_streams.api.embedding_models.embedding_model import (
    EmbeddingTokenUsage,
)
from flink_agentic_streams.api.resource import Resource, ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.integrations.common.dashscope.tests.http_fixture import (
    record_dashscope_requests as record_dashscope_requests,
)
from flink_agentic_streams.integrations.embedding_models.dashscope_embedding_model import (
    DashScopeEmbeddingModelConnection,
    DashScopeEmbeddingModelSetup,
)

test_model = os.environ.get("DASHSCOPE_EMBEDDING_MODEL", "text-embedding-v4")
api_key_available = "DASHSCOPE_API_KEY" in os.environ


def _make_ctx(get_resource) -> ResourceContext:
    ctx = MagicMock(spec=ResourceContext)
    ctx.get_resource = get_resource
    return ctx


@pytest.fixture
def live_connection() -> Iterator[DashScopeEmbeddingModelConnection]:
    connection = DashScopeEmbeddingModelConnection()
    try:
        connection.open()
        yield connection
    finally:
        connection.close()


@pytest.mark.integration
@pytest.mark.skipif(not api_key_available, reason="DashScope API key is not set")
def test_dashscope_embedding_model(
    live_connection: DashScopeEmbeddingModelConnection,
) -> None:
    """Test basic embedding functionality of DashScopeEmbeddingModelConnection."""

    def get_resource(name: str, type: ResourceType) -> Resource:
        if type == ResourceType.EMBEDDING_MODEL_CONNECTION:
            return live_connection
        else:
            msg = f"Unknown resource type: {type}"
            raise ValueError(msg)

    embedding_model = DashScopeEmbeddingModelSetup(
        model=test_model,
        connection="dashscope",
        resource_context=_make_ctx(get_resource),
    )
    embedding_model.open()

    response = embedding_model.embed(
        "The quality of the clothes is excellent, very beautiful, worth the wait, I like it and will buy here again"
    ).embeddings
    assert response is not None
    assert isinstance(response, list)
    assert len(response) > 0
    assert all(isinstance(x, float) for x in response)


@pytest.mark.integration
@pytest.mark.skipif(not api_key_available, reason="DashScope API key is not set")
def test_dashscope_embedding_with_text_type(
    live_connection: DashScopeEmbeddingModelConnection,
) -> None:
    """Test embedding with text_type parameter."""

    def get_resource(name: str, type: ResourceType) -> Resource:
        if type == ResourceType.EMBEDDING_MODEL_CONNECTION:
            return live_connection
        else:
            msg = f"Unknown resource type: {type}"
            raise ValueError(msg)

    embedding_model_query = DashScopeEmbeddingModelSetup(
        model=test_model,
        connection="dashscope",
        text_type="query",
        resource_context=_make_ctx(get_resource),
    )
    embedding_model_query.open()

    response_query = embedding_model_query.embed("Hello, Flink Agent!").embeddings
    assert response_query is not None
    assert isinstance(response_query, list)
    assert len(response_query) > 0

    embedding_model_doc = DashScopeEmbeddingModelSetup(
        model=test_model,
        connection="dashscope",
        text_type="document",
        resource_context=_make_ctx(get_resource),
    )
    embedding_model_doc.open()

    response_doc = embedding_model_doc.embed("Hello, Flink Agent!").embeddings
    assert response_doc is not None
    assert isinstance(response_doc, list)
    assert len(response_doc) > 0


@pytest.fixture
def connection() -> Iterator[DashScopeEmbeddingModelConnection]:
    conn = DashScopeEmbeddingModelConnection(api_key="fake-key")
    try:
        conn.open()
        yield conn
    finally:
        conn.close()


def test_text_embedding_sends_parameters_and_returns_vector(
    connection: DashScopeEmbeddingModelConnection, http_calls
) -> None:
    requests, responses = http_calls
    responses.append(
        httpx.Response(200, json={"output": {"embeddings": [{"embedding": [0.1]}]}})
    )
    setup = DashScopeEmbeddingModelSetup(
        connection="dashscope",
        resource_context=_make_ctx(lambda *_: connection),
        dimension=256,
        text_type="query",
        additional_kwargs={"instruct": "find rivers", "dimension": 512},
    )
    setup.open()

    result = setup.embed(
        "a river", dimension=768, headers={"x-example": "one"}, api_key="override"
    )
    assert result.embeddings == [0.1]
    [request] = requests
    assert request.url.path.endswith(
        "/services/embeddings/text-embedding/text-embedding"
    )
    assert request.headers["authorization"] == "Bearer override"
    assert request.headers["x-example"] == "one"
    assert json.loads(request.content) == {
        "model": "text-embedding-v4",
        "input": {"texts": ["a river"]},
        "parameters": {
            "instruct": "find rivers",
            "dimension": 768,
            "text_type": "query",
        },
    }


@pytest.mark.parametrize(
    ("named", "overrides", "expected", "endpoint"),
    [
        (
            {"api_type": "multimodal", "text_type": "document"},
            {"api_type": "text", "text_type": "query", "model": "123"},
            {"api_type": "text", "text_type": "query", "model": "123"},
            "/text-embedding/text-embedding",
        ),
        (
            {"api_type": "text", "text_type": "query"},
            {"api_type": "multimodal", "text_type": None, "model": None},
            {"api_type": "multimodal", "model": "qwen3-vl-embedding"},
            "/multimodal-embedding/multimodal-embedding",
        ),
    ],
)
def test_setup_reports_the_overrides_it_sends(
    connection, http_calls, named, overrides, expected, endpoint
) -> None:
    requests, responses = http_calls
    entry = {"index": 0, "embedding": [0.1]}
    responses.append(httpx.Response(200, json={"output": {"embeddings": [entry]}}))
    extras = MappingProxyType({**overrides, "dimension": 512, "output_type": "dense"})
    setup = DashScopeEmbeddingModelSetup(
        connection="dashscope",
        resource_context=_make_ctx(lambda *_: connection),
        model="named",
        dimension=256,
        instruct="find rivers",
        additional_kwargs=extras,
        **named,
    )
    expected = {**expected, "dimension": 512, "instruct": "find rivers"}
    assert setup.additional_kwargs == {"output_type": "dense"}
    reported = setup.model_dump(include={"text_type", *expected}, exclude_none=True)
    assert reported == expected

    setup.open()
    setup.embed("a river")

    [request] = requests
    assert request.url.path.endswith(endpoint)
    body = json.loads(request.content)
    sent = {"model": body["model"], **body["parameters"]}
    sent.pop("enable_fusion", None)
    del expected["api_type"]
    assert sent == {**expected, "output_type": "dense"}


def test_switching_api_checks_inherited_options_and_clears_for_one_call(
    connection: DashScopeEmbeddingModelConnection, http_calls
) -> None:
    requests, responses = http_calls
    setup = DashScopeEmbeddingModelSetup(
        connection="dashscope",
        resource_context=_make_ctx(lambda *_: connection),
        text_type="query",
        dimension=512,
        additional_kwargs={"output_type": "dense"},
    )
    setup.open()
    switch = {"model": "qwen3-vl-embedding", "api_type": "multimodal"}
    with pytest.raises(ValueError, match="text_type"):
        setup.embed("query", **switch)
    with pytest.raises(ValueError, match="enable_fusion"):
        setup.embed("query", **switch, text_type=None, enable_fusion=True)
    assert not requests

    for _ in range(2):
        result = {"embeddings": [{"index": 0, "embedding": [0.1]}]}
        responses.append(httpx.Response(200, json={"output": result}))
    setup.embed("query", **switch, text_type=None, dimension="256")
    setup.embed("query")

    multimodal, text = requests
    assert multimodal.url.path.endswith("/multimodal-embedding/multimodal-embedding")
    assert json.loads(multimodal.content)["parameters"] == {
        "dimension": 256,
        "enable_fusion": False,
        "output_type": "dense",
    }
    assert text.url.path.endswith("/text-embedding/text-embedding")
    assert json.loads(text.content)["model"] == "text-embedding-v4"
    assert json.loads(text.content)["parameters"] == {
        "dimension": 512,
        "text_type": "query",
        "output_type": "dense",
    }


@pytest.mark.parametrize(
    ("options", "error"),
    [
        ({"dimensions": 256}, "dimensions"),
        ({"dimension": 0}, "dimension"),
        ({"text_type": "queries"}, "text_type"),
        ({"additional_kwargs": None}, "additional_kwargs"),
        ({"additional_kwargs": {"additional_kwargs": {}}}, "additional_kwargs"),
        ({"additional_kwargs": {"instruct": 42}}, "instruct"),
        ({"additional_kwargs": {"api_type": "x"}}, "api_type"),
        ({"additional_kwargs": {"api_type": Path("multimodal")}}, "api_type"),
        ({"api_type": "multimodal", "text_type": "query"}, "text_type is not"),
        (
            {"api_type": "multimodal", "additional_kwargs": {"text_type": "query"}},
            "text_type is not",
        ),
    ],
)
def test_setup_rejects_invalid_options(options: dict, error: str) -> None:
    with pytest.raises(ValueError, match=error):
        DashScopeEmbeddingModelSetup(connection="dashscope", **options)


@pytest.mark.parametrize(
    ("named", "overrides", "error"),
    [
        ({}, {"dimension": 0}, "dimension"),
        ({}, {"dimension": "invalid-private-value"}, "dimension"),
        ({}, {"instruct": 42}, "instruct"),
        ({}, {"additional_kwargs": None}, "additional_kwargs"),
        ({}, {"additional_kwargs": {}}, "additional_kwargs"),
        ({}, {"additional_kwargs": {"dimension": 256}}, "additional_kwargs"),
        ({}, {"text_type": "queries"}, "text_type"),
        ({}, {"api_type": "x"}, "api_type"),
        ({}, {"api_type": Path("multimodal")}, "api_type: expected a string"),
        ({}, {"api_type": None}, "api_type: explicit null"),
        ({}, {"model": 456}, "model"),
        ({}, {"model": None}, "model: explicit null"),
        ({}, {"model": "   "}, "must not be blank"),
        ({}, {"api_type": "multimodal", "text_type": "query"}, "text_type is not"),
        ({"text_type": "query"}, {"api_type": "multimodal"}, "text_type is not"),
        ({"api_type": "multimodal"}, {"text_type": "query"}, "text_type is not"),
    ],
)
def test_setup_rejects_invalid_per_call_overrides(
    connection: DashScopeEmbeddingModelConnection,
    http_calls,
    named,
    overrides,
    error,
) -> None:
    requests, _ = http_calls
    setup = DashScopeEmbeddingModelSetup(
        connection="dashscope",
        resource_context=_make_ctx(lambda *_: connection),
        **named,
    )
    setup.open()
    with pytest.raises(ValueError, match=error) as raised:
        setup.embed("a river", **overrides)
    assert "invalid-private-value" not in str(raised.value)
    assert requests == []


@pytest.mark.parametrize(
    ("resource", "arguments", "error"),
    [
        (
            DashScopeEmbeddingModelSetup,
            {"connection": "dashscope", "dimension": "sk-SECRET"},
            "Expected an integer",
        ),
        (
            DashScopeEmbeddingModelConnection,
            {"api_key": "key", "max_retries": "sk-SECRET"},
            "Expected an integer",
        ),
        (
            DashScopeEmbeddingModelConnection,
            {"api_key": "key", "unknown": "sk-SECRET"},
            "Extra inputs are not permitted",
        ),
    ],
)
def test_creation_errors_hide_values(resource, arguments, error) -> None:
    with pytest.raises(ValueError, match=error) as raised:
        resource(**arguments)
    assert "sk-SECRET" not in str(raised.value)


def test_setup_error_hides_additional_kwargs() -> None:
    # Pydantic shortens the middle of a long input, so the key must come last.
    extras = {"text_type": 3, "api_key": "sk-SECRET"}
    with pytest.raises(ValueError, match="text_type") as error:
        DashScopeEmbeddingModelSetup(connection="dashscope", additional_kwargs=extras)
    assert "sk-SECRET" not in str(error.value)


@pytest.mark.parametrize(
    ("usage", "expected"),
    [
        (None, None),
        ({"total_tokens": 6}, EmbeddingTokenUsage(6, 6)),
        ({"input_tokens": 0, "total_tokens": 6}, EmbeddingTokenUsage(0, 6)),
        ({"prompt_tokens": 4}, EmbeddingTokenUsage(4, 4)),
        ({"input_tokens": 3}, EmbeddingTokenUsage(3, 3)),
        ({"prompt_tokens": "4"}, EmbeddingTokenUsage(4, 4)),
        ({"prompt_tokens": "unknown"}, None),
        ({"prompt_tokens": "unknown", "total_tokens": 5}, EmbeddingTokenUsage(5, 5)),
    ],
)
def test_batch_text_embedding_usage(
    connection: DashScopeEmbeddingModelConnection, http_calls, usage, expected
) -> None:
    requests, responses = http_calls
    output = {"embeddings": [{"embedding": [0.1]}, {"embedding": [0.2]}]}
    responses.append(httpx.Response(200, json={"output": output, "usage": usage}))

    result = connection.embed(["Text one", "Text two"], model=test_model)

    assert result.embeddings == [[0.1], [0.2]]
    assert result.token_usage == expected
    assert json.loads(requests[0].content)["input"] == {
        "texts": ["Text one", "Text two"]
    }


@pytest.mark.parametrize(
    ("api_type", "provider"),
    [("text", "TextEmbedding"), ("multimodal", "MultiModalEmbedding")],
)
def test_dashscope_embedding_error_handling(
    connection: DashScopeEmbeddingModelConnection, http_calls, api_type, provider
) -> None:
    _, responses = http_calls
    responses.append(
        httpx.Response(429, json={"code": "Throttling", "message": "Rate limit"})
    )
    with pytest.raises(
        RuntimeError, match=f"DashScope {provider} call failed: .*Rate limit"
    ) as error:
        connection.embed("Test text", api_type=api_type, model=test_model)
    assert isinstance(error.value.__cause__, DashScopeError)


def test_dashscope_embedding_without_api_key(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("DASHSCOPE_API_KEY", raising=False)
    with pytest.raises(ValueError, match="DashScope API key is not provided"):
        DashScopeEmbeddingModelConnection()


@pytest.mark.parametrize(
    ("api_type", "content", "error"),
    [
        (
            "text",
            [1, 2],
            "Each embedding input must be a string or a data content block",
        ),
        ("text", {"text": "caption"}, "an ordered sequence of inputs"),
        ("multimodal", {"text": "caption"}, "an ordered sequence of inputs"),
    ],
)
def test_dashscope_embedding_rejects_invalid_content_before_request(
    connection: DashScopeEmbeddingModelConnection,
    http_calls,
    api_type: str,
    content: list[int] | dict[str, str],
    error: str,
) -> None:
    requests, _ = http_calls
    with pytest.raises(TypeError, match=error):
        connection.embed(content, api_type=api_type, model=test_model)
    assert not requests


@pytest.fixture
def multimodal_embedding(
    connection: DashScopeEmbeddingModelConnection,
) -> DashScopeEmbeddingModelSetup:
    setup = DashScopeEmbeddingModelSetup(
        connection="dashscope",
        api_type="multimodal",
        dimension=256,
        resource_context=_make_ctx(lambda *_: connection),
    )
    setup.open()
    return setup


@pytest.mark.parametrize("api_type", ["text", "multimodal"])
@pytest.mark.parametrize(
    "model_options", [{}, {"model": None}, {"model": " custom-model "}]
)
def test_setup_model_and_override_reach_request(
    connection: DashScopeEmbeddingModelConnection,
    http_calls,
    api_type: str,
    model_options: dict,
) -> None:
    requests, responses = http_calls
    setup = DashScopeEmbeddingModelSetup(
        connection="conn",
        resource_context=_make_ctx(lambda *_: connection),
        api_type=api_type,
        **model_options,
    )
    setup.open()
    for overrides, expected in [
        ({}, setup.model),
        ({"model": "override-model"}, "override-model"),
        ({"model": "456"}, "456"),
    ]:
        responses.append(
            httpx.Response(
                200, json={"output": {"embeddings": [{"index": 0, "embedding": [0.1]}]}}
            )
        )
        setup.embed("first", **overrides)
        assert json.loads(requests[-1].content)["model"] == expected


@pytest.mark.parametrize("api_type", ["text", "multimodal"])
@pytest.mark.parametrize(
    "model_options",
    [{}, {"model": None}, {"model": ""}, {"model": "   "}, {"model": 42}],
)
def test_connection_requires_valid_model_before_request(
    connection: DashScopeEmbeddingModelConnection,
    http_calls,
    api_type: str,
    model_options: dict,
) -> None:
    requests, _ = http_calls
    with pytest.raises(ValueError, match="non-empty 'model'"):
        connection.embed("first", api_type=api_type, **model_options)
    assert not requests


def test_dashscope_multimodal_embedding_returns_one_ordered_vector_per_input(
    multimodal_embedding: DashScopeEmbeddingModelSetup, tmp_path: Path, http_calls
) -> None:
    requests, responses = http_calls
    query = tmp_path / "query.txt"
    query.write_text("This local file must stay local.", encoding="utf-8")
    image = ImageBlock.from_base64("image/png", "aW1hZ2U=")
    video_url = "https://example.invalid/video.mp4"
    video = VideoBlock.from_url("video/mp4", video_url)
    vectors = [[value] * 256 for value in (0.1, 0.2, 0.3)]
    responses.append(
        httpx.Response(
            200,
            json={
                "output": {
                    "embeddings": [
                        {"index": index, "embedding": vectors[index]}
                        for index in (2, 0, 1)
                    ]
                },
                "usage": {"input_tokens": 7, "total_tokens": 12},
            },
        )
    )

    result = multimodal_embedding.embed(
        [TextBlock(text=str(query)), image, video], fps=0.5
    )

    assert result.embeddings == vectors
    assert result.token_usage == EmbeddingTokenUsage(prompt_tokens=7, total_tokens=12)
    [request] = requests
    assert request.url.path.endswith(
        "/services/embeddings/multimodal-embedding/multimodal-embedding"
    )
    assert json.loads(request.content) == {
        "model": "qwen3-vl-embedding",
        "parameters": {"dimension": 256, "enable_fusion": False, "fps": 0.5},
        "input": {
            "contents": [
                {"text": str(query)},
                {"image": "data:image/png;base64,aW1hZ2U="},
                {"video": video_url},
            ]
        },
    }


def test_dashscope_multimodal_embedding_returns_one_vector_for_text_query(
    multimodal_embedding: DashScopeEmbeddingModelSetup,
    http_calls,
) -> None:
    requests, responses = http_calls
    responses.append(
        httpx.Response(
            200, json={"output": {"embeddings": [{"index": 0, "embedding": [0.5]}]}}
        )
    )

    assert multimodal_embedding.embed("a tree").embeddings == [0.5]
    assert json.loads(requests[0].content)["input"] == {
        "contents": [{"text": "a tree"}]
    }


@pytest.mark.parametrize("api_type", ["text", "multimodal"])
@pytest.mark.parametrize(
    "vector", [{}, {"embedding": []}, {"embedding": None}, {"embedding": "bad"}]
)
def test_embedding_rejects_missing_or_empty_vector(
    connection: DashScopeEmbeddingModelConnection, http_calls, api_type, vector
) -> None:
    _, responses = http_calls
    entry = {"index": 0, **vector}
    responses.append(httpx.Response(200, json={"output": {"embeddings": [entry]}}))
    with pytest.raises(RuntimeError, match="missing an embedding vector"):
        connection.embed("first", api_type=api_type, model=test_model)


@pytest.mark.parametrize("api_type", ["text", "multimodal"])
def test_empty_embedding_batch_needs_no_request(
    connection: DashScopeEmbeddingModelConnection, http_calls, api_type
) -> None:
    requests, _ = http_calls
    result = connection.embed([], api_type=api_type, model=test_model)
    assert result.embeddings == []
    assert result.token_usage is None
    assert not requests


def test_text_embedding_restores_input_order(
    connection: DashScopeEmbeddingModelConnection, http_calls
) -> None:
    _, responses = http_calls
    entries = [
        {"text_index": 2, "embedding": [0.3]},
        {"embedding": [0.2]},
        {"text_index": 0, "embedding": [0.1]},
    ]
    responses.append(httpx.Response(200, json={"output": {"embeddings": entries}}))
    result = connection.embed(["first", "second", "third"], model=test_model)
    assert result.embeddings == [[0.1], [0.2], [0.3]]


@pytest.mark.parametrize(
    ("content", "indices", "error"),
    [
        ("first", [], "returned 0 vectors for 1 inputs"),
        (["first", "second"], [{"text_index": 0}], "returned 1 vectors for 2 inputs"),
        (["first", "second"], [{"text_index": 1}, {}], "invalid or duplicate indices"),
        ("first", [{"text_index": 1}], "invalid or duplicate indices"),
    ],
)
def test_text_embedding_rejects_results_that_cannot_be_mapped_to_inputs(
    connection: DashScopeEmbeddingModelConnection, http_calls, content, indices, error
) -> None:
    _, responses = http_calls
    entries = [{**entry, "embedding": [0.1]} for entry in indices]
    responses.append(httpx.Response(200, json={"output": {"embeddings": entries}}))
    with pytest.raises(RuntimeError, match=error):
        connection.embed(content, model=test_model)


@pytest.mark.parametrize(
    ("indices", "error"),
    [
        ([{"index": 0}, {"index": 0}], "invalid or duplicate indices"),
        ([{}, {"index": 1}], "without an index"),
        ([{"index": -1}, {"index": 1}], "invalid or duplicate indices"),
        ([{"index": 0}, {"index": 2}], "invalid or duplicate indices"),
        ([{"index": 0}], "returned 1 vectors for 2 inputs"),
    ],
)
def test_dashscope_multimodal_embedding_rejects_invalid_results(
    multimodal_embedding: DashScopeEmbeddingModelSetup, http_calls, indices, error
) -> None:
    _, responses = http_calls
    entries = [{**entry, "embedding": [0.1]} for entry in indices]
    responses.append(httpx.Response(200, json={"output": {"embeddings": entries}}))

    with pytest.raises(RuntimeError, match=error):
        multimodal_embedding.embed(["first", "second"])


def test_dashscope_multimodal_embedding_rejects_inline_video_before_request(
    multimodal_embedding: DashScopeEmbeddingModelSetup,
    http_calls,
) -> None:
    requests, _ = http_calls
    video = VideoBlock.from_base64("video/mp4", "dmlkZW8=")
    with pytest.raises(UnsupportedContentBlockError, match=r"videos require HTTP\(S\)"):
        multimodal_embedding.embed(video)
    assert not requests


@pytest.mark.parametrize("api_type", ["text", "multimodal"])
@pytest.mark.parametrize(
    ("connection_options", "call_options", "expected"),
    [
        ({}, {}, 30.0),
        ({"timeout": 1.25}, {}, 1.25),
        ({"timeout": 1.25}, {"timeout": 2.5}, 2.5),
    ],
)
def test_timeout_reaches_sdk_transport(
    http_calls,
    api_type: str,
    connection_options: dict,
    call_options: dict,
    expected: float,
) -> None:
    connection = DashScopeEmbeddingModelConnection(
        api_key="fake-key", **connection_options
    )
    output = {"embeddings": [{"index": 0, "embedding": [1.0]}]}
    requests, responses = http_calls
    responses.append(httpx.Response(200, json={"output": output}))
    try:
        connection.open()
        result = connection.embed(
            "Hello", api_type=api_type, **call_options, model=test_model
        )
        assert result.embeddings == [1.0]
        [request] = requests
        assert set(request.extensions["timeout"].values()) == {expected}
    finally:
        connection.close()


@pytest.mark.parametrize("api_type", ["text", "multimodal"])
@pytest.mark.parametrize(
    ("options", "error"),
    [
        ({"input": ["override"]}, "as content"),
        ({"stream": True}, "stream=False"),
    ],
)
def test_embedding_rejects_unsupported_options_before_request(
    connection: DashScopeEmbeddingModelConnection, http_calls, api_type, options, error
) -> None:
    requests, _ = http_calls
    with pytest.raises(ValueError, match=error):
        connection.embed("Hello", api_type=api_type, **options, model=test_model)
    assert not requests
