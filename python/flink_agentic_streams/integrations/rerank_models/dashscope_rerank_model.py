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
from typing import Any, ClassVar, Mapping, Sequence

from pydantic import Field
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import (
    ImageBlock,
    TextBlock,
    UnsupportedContentBlockError,
    UrlSource,
    VideoBlock,
)
from flink_agentic_streams.api.configuration import NumericRange
from flink_agentic_streams.api.media.media_job import validate_positive_seconds
from flink_agentic_streams.api.rerank_models.rerank_model import (
    BaseRerankModelConnection,
    BaseRerankModelSetup,
    BaseRerankModelSetupConfiguration,
    RerankDocument,
    RerankHit,
    RerankQuery,
    RerankResult,
)
from flink_agentic_streams.api.resource import ResourceName
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import experimental
from flink_agentic_streams.integrations.common.dashscope.configuration import (
    DashScopeClientConfiguration,
    merge_model_options,
    model_kwargs,
)
from flink_agentic_streams.integrations.common.dashscope.utils import (
    DashScopeClientMixin,
    media_source_url,
    usage_counters,
)

_PROVIDER_LABEL = "DashScope"


@experimental(since=V1_0_0)
class DashScopeRerankConnectionConfiguration(DashScopeClientConfiguration):
    """DashScope rerank client options."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.RerankModel.DASHSCOPE_CONNECTION


class DashScopeRerankModelConnection(DashScopeClientMixin, BaseRerankModelConnection):
    """Manage the SDK client shared by DashScope rerank setups."""

    _configuration: ClassVar[type[DashScopeClientConfiguration]] = (
        DashScopeRerankConnectionConfiguration
    )

    def __init__(self, **kwargs: Any) -> None:
        """Validate descriptor options before resolving the API key."""
        super().__init__(**self._configuration._parse_resource_arguments(kwargs))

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


@experimental(since=V1_0_0)
class DashScopeRerankSetupConfiguration(BaseRerankModelSetupConfiguration):
    """DashScope rerank setup parameters."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.RerankModel.DASHSCOPE_SETUP

    TOP_N: ClassVar[ResourceOption[int]] = ResourceOption(
        "top_n",
        int,
        constraint=NumericRange.greater_than(0),
        description="Maximum number of ranked hits to return.",
    )
    RETURN_DOCUMENTS: ClassVar[ResourceOption[bool]] = ResourceOption(
        "return_documents",
        bool,
        description="Include the original documents in ranked hits.",
    )
    INSTRUCT: ClassVar[ResourceOption[str]] = ResourceOption(
        "instruct",
        str,
        description="Task instruction guiding rerank relevance.",
    )
    FPS: ClassVar[ResourceOption[float]] = ResourceOption(
        "fps",
        float,
        constraint=NumericRange.greater_than(0.0),
        description="Sampling frame rate for video documents.",
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        default={},
        description="Extra provider parameters overriding named rerank options.",
    )
    MODEL_OPTIONS = (TOP_N, RETURN_DOCUMENTS, INSTRUCT, FPS)

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate the effective rerank parameters after applying overrides."""
        super().__init__(
            merge_model_options(arguments, (self.MODEL, *self.MODEL_OPTIONS))
        )


class DashScopeRerankModelSetup(BaseRerankModelSetup):
    """Rank text and multimodal documents through a shared DashScope connection.

    Configure the model and default request parameters on the setup. Each call
    can override these defaults while keeping the same model and connection.
    """

    _connection_type = DashScopeRerankModelConnection
    _setup_configuration = DashScopeRerankSetupConfiguration

    top_n: int | None = None
    return_documents: bool | None = None
    instruct: str | None = None
    fps: float | None = None

    additional_kwargs: dict[str, Any] = Field(
        default_factory=DashScopeRerankSetupConfiguration.ADDITIONAL_KWARGS.get_default_value
    )

    @property
    @override
    def model_kwargs(self) -> dict[str, Any]:
        """Return effective DashScope rerank setup parameters."""
        return model_kwargs(
            self, self._setup_configuration.MODEL_OPTIONS, self.additional_kwargs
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
