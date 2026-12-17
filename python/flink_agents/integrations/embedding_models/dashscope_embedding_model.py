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
from typing import Any, Dict, Literal, Sequence, get_args
from urllib.parse import urlsplit

from dashscope.resources.embeddings import Embedding
from pydantic import Field

from flink_agents.api.chat_message import (
    Base64Source,
    DataContentBlock,
    ImageBlock,
    MediaBlock,
    TextBlock,
    UnsupportedContentBlockError,
    UrlSource,
    VideoBlock,
)
from flink_agents.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
    BaseEmbeddingModelSetup,
    EmbeddingContent,
    EmbeddingResult,
    EmbeddingTokenUsage,
    _text_embedding_input,
)
from flink_agents.integrations.common.dashscope.configuration import DEFAULT_MAX_RETRIES
from flink_agents.integrations.common.dashscope.utils import (
    DashScopeClientMixin,
    DashScopeTimeout,
    dashscope_request_errors,
    split_request_options,
    usage_counters,
)

DEFAULT_TIMEOUT = 30.0
DEFAULT_MODEL = "text-embedding-v4"
DEFAULT_MULTIMODAL_MODEL = "qwen3-vl-embedding"
_DashScopeApiType = Literal["text", "multimodal"]
_TEXT_PARAMETERS = ("text_type", "dimension", "output_type", "instruct")
_MULTIMODAL_PARAMETERS = (
    "dimension",
    "output_type",
    "instruct",
    "fps",
    "enable_fusion",
    "res_level",
    "max_video_frames",
)


def _encode_embedding_content(content: str | DataContentBlock) -> dict[str, str]:
    if isinstance(content, str):
        return {"text": content}
    if isinstance(content, TextBlock):
        return {"text": content.text}
    if not isinstance(content, MediaBlock):
        msg = "Each embedding input must be a string or a data content block"
        raise TypeError(msg)
    if isinstance(content, ImageBlock | VideoBlock):
        source = content.source
        if isinstance(source, UrlSource) and urlsplit(source.url).scheme in {
            "http",
            "https",
        }:
            return {content.type: source.url}
        if isinstance(content, ImageBlock) and isinstance(source, Base64Source):
            return {"image": f"data:{content.media_type};base64,{source.data}"}
        reason = (
            "images require HTTP(S) URLs or Base64 data, videos require HTTP(S) URLs"
        )
    else:
        reason = "multimodal embeddings support text, images, and videos"
    provider = "DashScope MultiModalEmbedding"
    raise UnsupportedContentBlockError.for_block(provider, content, reason)


def _order_embeddings(
    entries: list[Embedding], expected: int, provider: str, *, require_index: bool
) -> list[list[float]]:
    if len(entries) != expected:
        msg = f"{provider} returned {len(entries)} vectors for {expected} inputs"
        raise RuntimeError(msg)
    vectors: dict[int, list[float]] = {}
    for position, entry in enumerate(entries):
        # A text response without an index uses response order. The SDK defaults
        # absent indices to zero, so distinguish an explicit zero from its default.
        if "index" in entry.model_fields_set:
            index = entry.index
        elif require_index:
            msg = (
                f"{provider} returned a vector without an index at position {position}"
            )
            raise RuntimeError(msg)
        else:
            index = position
        if not 0 <= index < expected or index in vectors:
            msg = f"{provider} returned invalid or duplicate indices"
            raise RuntimeError(msg)
        if not entry.embedding:
            msg = f"{provider} response is missing an embedding vector at position {position}"
            raise RuntimeError(msg)
        vectors[index] = entry.embedding
    return [vectors[index] for index in range(expected)]


def _token_count(value: int | float | str | None) -> int | None:
    if isinstance(value, str):
        try:
            value = int(value)
        except ValueError:
            return None
    if isinstance(value, float) and value.is_integer():
        value = int(value)
    return value if isinstance(value, int) and value >= 0 else None


class DashScopeEmbeddingModelConnection(
    DashScopeClientMixin, BaseEmbeddingModelConnection
):
    """DashScope Embedding Model Connection which manages connection to DashScope API.

    Visit https://dashscope.console.aliyun.com/ to get your API key.

    Attributes:
    ----------
    api_key : str
        DashScope API key for authentication.
    timeout : float
        The timeout for making http request to DashScope API server.
    max_retries : int
        Maximum SDK retries per request. Defaults to zero.
    """

    timeout: DashScopeTimeout = DEFAULT_TIMEOUT

    def __init__(
        self,
        api_key: str | None = None,
        timeout: float = DEFAULT_TIMEOUT,
        max_retries: int = DEFAULT_MAX_RETRIES,
        **kwargs: Any,
    ) -> None:
        """Create a connection with the configured timeout and SDK retry limit."""
        super().__init__(
            api_key=api_key, timeout=timeout, max_retries=max_retries, **kwargs
        )

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate embeddings and return DashScope token usage when available.

        The ``model`` keyword argument must be a non-blank string.
        Default models are supplied by the setup.
        """
        api_type = kwargs.pop("api_type", "text")
        if api_type not in get_args(_DashScopeApiType):
            msg = "DashScope embedding api_type must be 'text' or 'multimodal'"
            raise ValueError(msg)
        if "input" in kwargs:
            msg = "Pass the embedding input as content"
            raise ValueError(msg)
        options = split_request_options(kwargs, default_timeout=self.timeout)
        single = isinstance(content, str | TextBlock | MediaBlock)
        if not single and not isinstance(content, Sequence):
            msg = (
                "Embedding content must be a string, a data content block, "
                "or an ordered sequence of inputs"
            )
            raise TypeError(msg)

        multimodal = api_type == "multimodal"
        provider = (
            "DashScope MultiModalEmbedding" if multimodal else "DashScope TextEmbedding"
        )
        model = kwargs.pop("model", None)
        if not isinstance(model, str) or not model.strip():
            msg = "DashScope embedding requires a non-empty 'model' in the call parameters."
            raise ValueError(msg)
        named = _MULTIMODAL_PARAMETERS if multimodal else _TEXT_PARAMETERS
        sdk_parameters = {name: kwargs.pop(name) for name in named if name in kwargs}
        sdk_input: str | Sequence[str] | list[dict[str, str]]
        if multimodal:
            if kwargs.pop("text_type", None) is not None:
                msg = "DashScope text_type is only supported by the text embedding API"
                raise ValueError(msg)
            if sdk_parameters.setdefault("enable_fusion", False) is not False:
                msg = "DashScope requires enable_fusion=False to return one vector per input"
                raise ValueError(msg)
            items = [content] if single else content
            # DashScope requires every item in a mixed batch to use the object form.
            sdk_input = [_encode_embedding_content(item) for item in items]
        else:
            sdk_input = _text_embedding_input(content, provider)
            if not single and any(not isinstance(item, str) for item in sdk_input):
                msg = "Each embedding input must be a string or a data content block"
                raise TypeError(msg)

        expected = 1 if single else len(sdk_input)
        if expected == 0:
            return EmbeddingResult(embeddings=[])
        client = self._sdk_client
        api = client.multimodal.embeddings if multimodal else client.embeddings
        with dashscope_request_errors(f"{provider} call failed"):
            response = api.create(
                model=model,
                input=sdk_input,
                parameters=kwargs,
                **sdk_parameters,
                **options,
            )

        # Native models may report input_tokens, prompt_tokens, or just total_tokens.
        usage = usage_counters(response.usage)
        total_tokens = _token_count(usage.get("total_tokens"))
        prompt_tokens = _token_count(usage.get("input_tokens"))
        if prompt_tokens is None:
            prompt_tokens = _token_count(usage.get("prompt_tokens"))
        if prompt_tokens is None:
            prompt_tokens = total_tokens
        token_usage = None
        if prompt_tokens is not None:
            token_usage = EmbeddingTokenUsage(
                prompt_tokens=prompt_tokens,
                total_tokens=total_tokens
                if total_tokens is not None
                else prompt_tokens,
            )

        embeddings = _order_embeddings(
            response.embeddings, expected, provider, require_index=multimodal
        )
        return EmbeddingResult(
            embeddings=embeddings[0] if single else embeddings,
            token_usage=token_usage,
        )


class DashScopeEmbeddingModelSetup(BaseEmbeddingModelSetup):
    """The settings for DashScope embedding model.

    Attributes:
    ----------
    connection : str
        Name of the referenced connection. (Inherited from BaseEmbeddingModelSetup)
    model : str
        Name of the embedding model to use. (Inherited from BaseEmbeddingModelSetup)
    api_type : Literal["text", "multimodal"]
        Select the DashScope text or multimodal embedding API.
    text_type : str | None
        The type of input text. Optional values: "query" or "document".
        Used to optimize embeddings for different use cases on the text API.
    dimension : int | None
        The number of dimensions for the output embedding vector.
        Only supported in certain models (e.g., text-embedding-v3 and later).
    additional_kwargs : Dict[str, Any]
        Additional parameters for the selected DashScope embedding API.
    """

    api_type: _DashScopeApiType = Field(
        default="text",
        description="The DashScope embedding API to call.",
    )
    text_type: str | None = Field(
        default=None,
        description='The type of input text. Optional values: "query" or "document".',
    )
    dimension: int | None = Field(
        default=None,
        description="The number of dimensions for the output embedding vector.",
    )
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=dict,
        description="Additional parameters for the selected DashScope embedding API.",
    )

    def __init__(
        self,
        *,
        connection: str,
        model: str | None = None,
        api_type: _DashScopeApiType = "text",
        text_type: str | None = None,
        dimension: int | None = None,
        additional_kwargs: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        """Init method."""
        if model is None:
            model = (
                DEFAULT_MULTIMODAL_MODEL if api_type == "multimodal" else DEFAULT_MODEL
            )
        super().__init__(
            connection=connection,
            model=model,
            api_type=api_type,
            text_type=text_type,
            dimension=dimension,
            additional_kwargs=additional_kwargs or {},
            **kwargs,
        )

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return DashScope embedding model configuration."""
        base_kwargs: Dict[str, Any] = {
            "model": self.model,
            "api_type": self.api_type,
        }

        if self.text_type is not None:
            base_kwargs["text_type"] = self.text_type

        if self.dimension is not None:
            base_kwargs["dimension"] = self.dimension

        return {
            **base_kwargs,
            **self.additional_kwargs,
        }
