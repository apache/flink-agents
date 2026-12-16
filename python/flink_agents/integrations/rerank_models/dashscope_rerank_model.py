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
from typing import Any, Mapping, Sequence

from pydantic import Field, field_validator
from typing_extensions import override

from flink_agents.api.chat_message import (
    ImageBlock,
    TextBlock,
    UnsupportedContentBlockError,
    UrlSource,
    VideoBlock,
)
from flink_agents.api.media.media_job import validate_positive_seconds
from flink_agents.api.rerank_models.rerank_model import (
    BaseRerankModelConnection,
    BaseRerankModelSetup,
    RerankDocument,
    RerankHit,
    RerankQuery,
    RerankResult,
)
from flink_agents.integrations.common.dashscope.configuration import merge_model_kwargs
from flink_agents.integrations.common.dashscope.utils import (
    DashScopeClientMixin,
    media_source_url,
    usage_counters,
)

_PROVIDER_LABEL = "DashScope"


class DashScopeRerankModelConnection(DashScopeClientMixin, BaseRerankModelConnection):
    """Manage the SDK client shared by DashScope rerank setups."""

    @override
    def rerank(
        self,
        query: RerankQuery,
        documents: Sequence[RerankDocument],
        *,
        model: str,
        model_parameters: Mapping[str, Any] | None = None,
        timeout: float | None = None,
    ) -> RerankResult:
        """Rank documents with one DashScope rerank request."""
        if not isinstance(model, str) or not model.strip():
            msg = "model must be a non-blank string."
            raise ValueError(msg)
        timeout = (
            None
            if timeout is None
            else validate_positive_seconds(timeout, "request timeout")
        )
        if not documents:
            msg = "Rerank requires at least one document."
            raise ValueError(msg)
        parameters = dict(model_parameters or {})
        parameters.pop("model", None)
        top_n = parameters.pop("top_n", None)
        return_documents = parameters.pop("return_documents", None)
        instruct = parameters.pop("instruct", None)
        encoded_query = _query_value(query)
        encoded_documents = [_document_value(document) for document in documents]
        encoded_query, encoded_documents = _uniform_multimodal_values(
            encoded_query, encoded_documents
        )
        created = self._sdk_client.rerank.create(
            model=model,
            query=encoded_query,
            documents=encoded_documents,
            top_n=top_n,
            return_documents=return_documents,
            instruct=instruct,
            parameters=parameters or None,
            timeout=timeout,
        )
        return _result_from_sdk(
            created,
            documents,
            return_documents=return_documents,
        )


class DashScopeRerankModelSetup(BaseRerankModelSetup):
    """Rank text and multimodal documents through a shared DashScope connection.

    Configure the model and default request parameters on the setup. Each call
    can override these defaults while keeping the same model and connection.
    """

    _connection_type = DashScopeRerankModelConnection

    top_n: int | None = Field(
        default=None,
        gt=0,
        description="Maximum number of ranked hits to return.",
    )
    return_documents: bool | None = Field(
        default=None,
        description="Whether hits include the original document.",
    )
    instruct: str | None = Field(
        default=None,
        description="Task instruction guiding rerank relevance.",
    )
    fps: float | None = Field(
        default=None,
        gt=0,
        allow_inf_nan=False,
        description="Sampling frame rate for video documents.",
    )
    additional_kwargs: dict[str, Any] = Field(
        default_factory=dict,
        description=(
            "Additional DashScope rerank parameters. Shallow-copied at "
            "configuration time, merged over explicit setup fields, and overridden "
            "by per-call model_parameters; nested values are not mutated during "
            "execution."
        ),
    )

    @field_validator("additional_kwargs", mode="before")
    @classmethod
    def _normalize_null_additional_kwargs(cls, value: Any) -> Any:
        return {} if value is None else value

    @property
    @override
    def model_kwargs(self) -> dict[str, Any]:
        """Return effective DashScope rerank setup parameters."""
        return merge_model_kwargs(
            {
                "model": self.model,
                "top_n": self.top_n,
                "return_documents": self.return_documents,
                "instruct": self.instruct,
                "fps": self.fps,
            },
            self.additional_kwargs,
        )


def _uniform_multimodal_values(
    query: str | dict[str, str],
    documents: Sequence[str | dict[str, str]],
) -> tuple[str | dict[str, str], list[str | dict[str, str]]]:
    """Use one document shape when any input is an image or video."""
    if isinstance(query, str) and all(isinstance(item, str) for item in documents):
        return query, list(documents)
    if isinstance(query, str):
        query = {"text": query}
    return query, [
        {"text": item} if isinstance(item, str) else item for item in documents
    ]


def _query_value(query: RerankQuery) -> str | dict[str, str]:
    if isinstance(query, TextBlock):
        if not query.text:
            msg = "Rerank requires a non-empty query."
            raise ValueError(msg)
        return query.text
    if isinstance(query, ImageBlock):
        return {"image": media_source_url(query)}
    reason = "rerank accepts a text or image query"
    raise UnsupportedContentBlockError.for_block(_PROVIDER_LABEL, query, reason)


def _document_value(document: RerankDocument) -> str | dict[str, str]:
    if isinstance(document, TextBlock):
        if not document.text:
            msg = "Rerank documents must contain text."
            raise ValueError(msg)
        return document.text
    if isinstance(document, ImageBlock):
        return {"image": media_source_url(document)}
    if isinstance(document, VideoBlock):
        return {"video": _video_url(document)}
    reason = "rerank accepts text, image, and video documents"
    raise UnsupportedContentBlockError.for_block(_PROVIDER_LABEL, document, reason)


def _video_url(block: VideoBlock) -> str:
    if not isinstance(block.source, UrlSource):
        raise UnsupportedContentBlockError.for_block(
            _PROVIDER_LABEL, block, "rerank video requires an http or https URL"
        )
    return media_source_url(block)


def _result_from_sdk(
    created: Any,
    documents: Sequence[RerankDocument],
    *,
    return_documents: bool | None,
) -> RerankResult:
    hits = []
    for item in created.results:
        index = item.index
        if not 0 <= index < len(documents):
            msg = (
                f"A rerank result returned document index {index}, but the request "
                f"contained {len(documents)} documents."
            )
            raise ValueError(msg)
        hits.append(
            RerankHit(
                index=index,
                relevance_score=item.relevance_score,
                document=documents[index] if return_documents else None,
            )
        )
    return RerankResult(
        results=hits,
        usage=usage_counters(created.usage),
        request_id=created.request_id or None,
    )
