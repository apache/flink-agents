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
from collections.abc import Mapping
from typing import Annotated, Any, ClassVar, Dict, Literal, Sequence, get_args
from urllib.parse import urlsplit

from dashscope.resources.embeddings import Embedding
from pydantic import ConfigDict, Field, ValidationError

from flink_agents.api.api_versions import V1_0_0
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
from flink_agents.api.configuration import AllowedValues, NumericRange
from flink_agents.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
    BaseEmbeddingModelSetup,
    BaseEmbeddingModelSetupConfiguration,
    EmbeddingContent,
    EmbeddingResult,
    EmbeddingTokenUsage,
    _text_embedding_input,
)
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental, stable
from flink_agents.integrations.common.dashscope.configuration import (
    API_KEY_OPTION,
    BASE_URL_OPTION,
    DEFAULT_MAX_RETRIES,
    MAX_RETRIES_OPTION,
    REGION_OPTION,
    WORKSPACE_OPTION,
    merge_model_options,
    model_kwargs,
    validate_connection_strings,
    without_values,
)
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
_DEFAULT_API_TYPE = "text"
_MULTIMODAL_TEXT_TYPE_ERROR = (
    "text_type is not supported with api_type='multimodal'. "
    "Remove text_type or set api_type='text'."
)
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


@stable(since=V1_0_0)
class DashScopeEmbeddingConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for ``DashScopeEmbeddingModelConnection``."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.DASHSCOPE_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = API_KEY_OPTION
    TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "timeout",
        float,
        DEFAULT_TIMEOUT,
        constraint=NumericRange.greater_than(0.0),
        description="HTTP request timeout in seconds.",
    )
    MAX_RETRIES: ClassVar[ResourceOption[int]] = MAX_RETRIES_OPTION
    REGION: ClassVar[ResourceOption[str]] = REGION_OPTION
    WORKSPACE: ClassVar[ResourceOption[str]] = WORKSPACE_OPTION
    BASE_URL: ClassVar[ResourceOption[str]] = BASE_URL_OPTION

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate credentials and gateway settings before conversion.

        Raises:
            ValueError: If a parameter is unknown or has an invalid value. The
                message does not contain the value.
        """
        validate_connection_strings(arguments)
        try:
            super().__init__(arguments)
        except ValidationError as exc:
            raise without_values(exc) from None


class DashScopeEmbeddingModelConnection(
    DashScopeClientMixin, BaseEmbeddingModelConnection
):
    """DashScope Embedding Model Connection which manages connection to DashScope API.

    Visit https://dashscope.console.aliyun.com/ to get your API key.

    Parameters are declared in ``DashScopeEmbeddingConnectionConfiguration``.
    Unknown parameters are rejected.

    Attributes:
    ----------
    api_key : str
        DashScope API key for authentication. Defaults to ``DASHSCOPE_API_KEY``.
    timeout : float
        Timeout in seconds for each HTTP request; greater than 0 (default: 30).
    max_retries : int
        Maximum SDK retries per request. Defaults to zero.
    region : str | None
        DashScope gateway region. The SDK resolves it when omitted.
    workspace : str | None
        Bailian workspace ID.
    base_url : str | None
        Custom HTTP API root overriding the gateway URL; must not be blank. Must not
        contain credentials, because it may appear in logs and error messages.
    """

    _configuration: ClassVar[type[DashScopeEmbeddingConnectionConfiguration]] = (
        DashScopeEmbeddingConnectionConfiguration
    )

    timeout: DashScopeTimeout = DEFAULT_TIMEOUT

    def __init__(
        self,
        api_key: str | None = None,
        timeout: float = DEFAULT_TIMEOUT,
        max_retries: int = DEFAULT_MAX_RETRIES,
        **kwargs: Any,
    ) -> None:
        """Create a connection with the configured timeout and SDK retry limit."""
        kwargs.update(api_key=api_key, timeout=timeout, max_retries=max_retries)
        super().__init__(**self._configuration._parse_resource_arguments(kwargs))

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate embeddings and return DashScope token usage when available.

        The ``model`` keyword argument must be a non-blank string.
        Default models are supplied by the setup. A call that changes ``api_type``
        must also pass a ``model`` for that API. Model parameters such as ``dimension``
        are sent without the setup's checks.
        """
        api_type = kwargs.pop("api_type", _DEFAULT_API_TYPE)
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


@stable(since=V1_0_0)
class DashScopeEmbeddingSetupConfiguration(BaseEmbeddingModelSetupConfiguration):
    """Initialization parameters for ``DashScopeEmbeddingModelSetup``.

    Entries of ``additional_kwargs`` named like a model parameter override it before
    validation. An omitted or ``None`` ``model`` uses the default for ``api_type``.
    """

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.DASHSCOPE_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        DEFAULT_MODEL,
        description=(
            "DashScope embedding model name. Null uses the default, which is"
            f" {DEFAULT_MULTIMODAL_MODEL} for api_type='multimodal'."
        ),
    )
    API_TYPE: Annotated[ResourceOption[str], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "api_type",
            str,
            _DEFAULT_API_TYPE,
            constraint=AllowedValues(get_args(_DashScopeApiType)),
            description="Select the text or multimodal embedding API.",
        )
    )
    TEXT_TYPE: ClassVar[ResourceOption[str]] = ResourceOption(
        "text_type",
        str,
        constraint=AllowedValues(("query", "document")),
        description='Input type for the text API: "query" or "document".',
    )
    DIMENSION: ClassVar[ResourceOption[int]] = ResourceOption(
        "dimension",
        int,
        constraint=NumericRange.greater_than(0),
        description="Number of dimensions of the output vectors.",
    )
    INSTRUCT: Annotated[ResourceOption[str], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "instruct",
            str,
            description=(
                "Task instruction for queries. The text API ignores it unless"
                " text_type is 'query'."
            ),
        )
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        {},
        description="Additional DashScope parameters overriding named model parameters.",
    )

    _MODEL_OPTIONS = (API_TYPE, TEXT_TYPE, DIMENSION, INSTRUCT)

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate the effective parameters after applying overrides.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        merged = merge_model_options(arguments, (self.MODEL, *self._MODEL_OPTIONS))
        multimodal = merged.get("api_type") == "multimodal"
        if merged.get("model") is None:
            merged["model"] = DEFAULT_MULTIMODAL_MODEL if multimodal else DEFAULT_MODEL
        try:
            super().__init__(merged)
        except ValidationError as exc:
            raise without_values(exc) from None
        if multimodal and self.get(self.TEXT_TYPE) is not None:
            raise ValueError(_MULTIMODAL_TEXT_TYPE_ERROR)


class DashScopeEmbeddingModelSetup(BaseEmbeddingModelSetup):
    """The settings for DashScope embedding model.

    Parameters are declared in ``DashScopeEmbeddingSetupConfiguration``.
    Unknown parameters are rejected.

    Attributes:
    ----------
    connection : str
        Required non-blank name of the referenced connection.
    model : str
        Name of the embedding model to use. Defaults to ``text-embedding-v4`` for
        the text API and ``qwen3-vl-embedding`` for the multimodal API.
    api_type : Literal["text", "multimodal"]
        Select the DashScope text or multimodal embedding API (default: text).
    text_type : str | None
        The type of input text, "query" or "document". Used to optimize embeddings
        for different use cases; rejected with the multimodal API.
    dimension : int | None
        The number of dimensions for the output embedding vector; greater than 0.
        Only supported in certain models (e.g., text-embedding-v3 and later).
    instruct : str | None
        Task instruction that helps the model understand a query. The text API
        ignores it unless ``text_type`` is "query".
    additional_kwargs : Dict[str, Any]
        Additional parameters for the selected DashScope embedding API. Entries named
        model, api_type, text_type, dimension, or instruct override the named
        parameters and are validated; other entries are not checked (default: empty).
    """

    # Errors must not print additional_kwargs, which may contain an API key.
    model_config = ConfigDict(hide_input_in_errors=True)

    _setup_configuration: ClassVar[type[DashScopeEmbeddingSetupConfiguration]] = (
        DashScopeEmbeddingSetupConfiguration
    )

    model: str = Field(
        default=DashScopeEmbeddingSetupConfiguration.MODEL.get_default_value(),
        description=DashScopeEmbeddingSetupConfiguration.MODEL.get_description(),
    )
    api_type: _DashScopeApiType = Field(
        default=DashScopeEmbeddingSetupConfiguration.API_TYPE.get_default_value(),
        description=DashScopeEmbeddingSetupConfiguration.API_TYPE.get_description(),
    )
    text_type: str | None = Field(
        default=DashScopeEmbeddingSetupConfiguration.TEXT_TYPE.get_default_value(),
        description=DashScopeEmbeddingSetupConfiguration.TEXT_TYPE.get_description(),
    )
    dimension: int | None = Field(
        default=DashScopeEmbeddingSetupConfiguration.DIMENSION.get_default_value(),
        description=DashScopeEmbeddingSetupConfiguration.DIMENSION.get_description(),
    )
    instruct: str | None = Field(
        default=DashScopeEmbeddingSetupConfiguration.INSTRUCT.get_default_value(),
        description=DashScopeEmbeddingSetupConfiguration.INSTRUCT.get_description(),
    )
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=DashScopeEmbeddingSetupConfiguration.ADDITIONAL_KWARGS.get_default_value,
        description=DashScopeEmbeddingSetupConfiguration.ADDITIONAL_KWARGS.get_description(),
    )

    def __init__(
        self,
        *,
        connection: str,
        model: str | None = None,
        api_type: _DashScopeApiType = _DEFAULT_API_TYPE,
        text_type: str | None = None,
        dimension: int | None = None,
        instruct: str | None = None,
        additional_kwargs: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        """Create a setup from its declared initialization parameters.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        super().__init__(
            connection=connection,
            model=model,
            api_type=api_type,
            text_type=text_type,
            dimension=dimension,
            instruct=instruct,
            additional_kwargs=additional_kwargs,
            **kwargs,
        )

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Embed content, checking per-call overrides of declared model parameters.

        Overrides of ``model``, ``api_type``, ``text_type``, ``dimension`` and
        ``instruct`` are checked by the rules used at initialization, before any
        request: ``model`` and ``api_type`` must not be ``None``, ``model`` must not
        be blank, and the effective ``api_type`` and ``text_type`` must be
        compatible. Other provider-specific parameters are passed through.

        Raises:
            ValueError: If an override of a declared model parameter is invalid.
        """
        options = self._setup_configuration
        for option in (options.MODEL, *options._MODEL_OPTIONS):
            key = option.get_key()
            if key not in kwargs:
                continue
            value = kwargs[key]
            if value is None and option.get_default_value() is not None:
                msg = f"{key}: explicit null is not allowed"
                raise ValueError(msg)
            option.validate(value)
        model = kwargs.get(options.MODEL.get_key())
        if model is not None and not model.strip():
            msg = "Embedding model setup model must not be blank."
            raise ValueError(msg)
        api_type = kwargs.get(options.API_TYPE.get_key(), self.api_type)
        text_type = kwargs.get(options.TEXT_TYPE.get_key(), self.text_type)
        if api_type == "multimodal" and text_type is not None:
            raise ValueError(_MULTIMODAL_TEXT_TYPE_ERROR)
        return super().embed(content, **kwargs)

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return the effective named parameters and the additional DashScope ones."""
        return model_kwargs(
            self, self._setup_configuration._MODEL_OPTIONS, self.additional_kwargs
        )
