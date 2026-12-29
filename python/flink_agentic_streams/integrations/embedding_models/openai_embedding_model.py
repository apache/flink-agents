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
import array
import base64
import sys
from collections.abc import Mapping
from typing import Annotated, Any, ClassVar, Dict, Sequence, cast

from openai import NOT_GIVEN, OpenAI
from pydantic import Field, PrivateAttr
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.configuration import (
    AllowedValues,
    NonBlank,
    NumericRange,
)
from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
    BaseEmbeddingModelSetup,
    BaseEmbeddingModelSetupConfiguration,
    EmbeddingContent,
    EmbeddingResult,
    EmbeddingTokenUsage,
    _text_embedding_input,
)
from flink_agentic_streams.api.resource import ResourceName
from flink_agentic_streams.api.resource_configuration import ResourceConfiguration
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import Experimental, experimental, stable

DEFAULT_TIMEOUT = 30.0
DEFAULT_BASE_URL = "https://api.openai.com/v1"
DEFAULT_MAX_RETRIES = 3
DEFAULT_ENCODING_FORMAT = "float"
# The OpenAI client times out at once for timeouts near 2**32 milliseconds.
MAX_TIMEOUT_SECONDS = 2_147_483.647
# Integer options share the range of the Java int options.
MAX_INT = 2_147_483_647
_UNSET = object()


def _validate_string_map(key: str, values: dict | None) -> None:
    """Require string names and values for HTTP headers and query parameters."""
    if values is not None and any(
        not isinstance(k, str) or not isinstance(v, str) for k, v in values.items()
    ):
        msg = f"{key}: expected string names and values"
        raise ValueError(msg)


@stable(since=V1_0_0)
class OpenAIEmbeddingConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for ``OpenAIEmbeddingModelConnection``.

    ``timeout`` is a number of seconds between 0 and 2147483.647; 0 disables
    timeouts.
    """

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.OPENAI_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key",
        str,
        required=True,
        constraint=NonBlank(),
        description=(
            "OpenAI API key; must be non-blank. For an OpenAI-compatible server"
            ' without authentication, pass a placeholder such as "unused".'
        ),
    )
    BASE_URL: ClassVar[ResourceOption[str]] = ResourceOption(
        "base_url",
        str,
        DEFAULT_BASE_URL,
        constraint=NonBlank(),
        description=(
            "http or https base URL of the OpenAI API or of an OpenAI-compatible"
            " server."
        ),
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "timeout",
        float,
        DEFAULT_TIMEOUT,
        constraint=NumericRange.closed(0.0, MAX_TIMEOUT_SECONDS),
        description=(
            "Timeout for each request attempt, from 0 to 2147483.647 seconds; 0"
            " disables timeouts."
        ),
    )
    MAX_RETRIES: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_retries",
        int,
        DEFAULT_MAX_RETRIES,
        constraint=NumericRange.closed(0, MAX_INT),
        description="Retries the OpenAI SDK makes after a failed request attempt.",
    )
    DEFAULT_HEADERS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "default_headers",
        dict,
        description=(
            "Extra HTTP headers for every request, such as OpenAI-Organization"
            " and OpenAI-Project."
        ),
    )
    DEFAULT_QUERY: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "default_query", dict, description="URL query parameters for every request."
        )
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Parse the connection arguments, rejecting unknown parameters.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        super().__init__(arguments)
        _validate_string_map("default_headers", self.get(self.DEFAULT_HEADERS))
        _validate_string_map("default_query", self.get(self.DEFAULT_QUERY))


_CONNECTION_KEYS = (
    OpenAIEmbeddingConnectionConfiguration.API_KEY.get_key(),
    OpenAIEmbeddingConnectionConfiguration.BASE_URL.get_key(),
    OpenAIEmbeddingConnectionConfiguration.MAX_RETRIES.get_key(),
    OpenAIEmbeddingConnectionConfiguration.DEFAULT_HEADERS.get_key(),
    OpenAIEmbeddingConnectionConfiguration.DEFAULT_QUERY.get_key(),
)


def _reject_connection_options(parameters: Mapping[str, Any]) -> None:
    for key in _CONNECTION_KEYS:
        if key in parameters:
            msg = f"{key}: set this option on the OpenAI embedding connection only"
            raise ValueError(msg)


@stable(since=V1_0_0)
class OpenAIEmbeddingSetupConfiguration(BaseEmbeddingModelSetupConfiguration):
    """Initialization parameters for ``OpenAIEmbeddingModelSetup``.

    Entries of ``additional_kwargs`` override named parameters before validation.
    Other entries, such as ``user``, are request body properties.
    """

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.OPENAI_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        required=True,
        constraint=NonBlank(),
        description="OpenAI embedding model name, such as text-embedding-3-small.",
    )
    ENCODING_FORMAT: ClassVar[ResourceOption[str]] = ResourceOption(
        "encoding_format",
        str,
        DEFAULT_ENCODING_FORMAT,
        constraint=AllowedValues(("float", "base64")),
        description=(
            "Format OpenAI returns the embeddings in: float or base64; base64"
            " responses are decoded."
        ),
    )
    DIMENSIONS: ClassVar[ResourceOption[int]] = ResourceOption(
        "dimensions",
        int,
        constraint=NumericRange.closed(1, MAX_INT),
        description=(
            "Number of dimensions of the output embeddings; omitted uses the"
            " model default."
        ),
    )

    EXTRA_HEADERS: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "extra_headers",
            dict,
            description="HTTP headers that override connection defaults.",
        )
    )
    EXTRA_QUERY: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "extra_query",
            dict,
            description="URL query parameters that override matching connection defaults.",
        )
    )
    TIMEOUT: Annotated[ResourceOption[float], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "timeout",
            float,
            constraint=NumericRange.closed(0.0, MAX_TIMEOUT_SECONDS),
            description="Override the connection timeout in seconds. Zero disables timeouts.",
        )
    )

    OPTIONS: ClassVar[tuple[str, ...]] = (
        MODEL.get_key(),
        ENCODING_FORMAT.get_key(),
        DIMENSIONS.get_key(),
        EXTRA_HEADERS.get_key(),
        EXTRA_QUERY.get_key(),
        TIMEOUT.get_key(),
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate the effective parameters after applying OpenAI overrides.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        super().__init__(arguments)
        _validate_string_map("extra_headers", self.get(self.EXTRA_HEADERS))
        _validate_string_map("extra_query", self.get(self.EXTRA_QUERY))
        _reject_connection_options(self.get(self.ADDITIONAL_KWARGS))

    @classmethod
    @override
    @experimental(since=V1_0_0)
    def parse_parameters(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Parse flat overrides without admitting connection options into the body."""
        overrides = super().parse_parameters(arguments)
        _reject_connection_options(overrides)
        _validate_string_map("extra_headers", overrides.get("extra_headers"))
        _validate_string_map("extra_query", overrides.get("extra_query"))
        return overrides


def _usage_count(value: Any) -> int | None:
    """A token count, or None when a compatible server sends something unusable."""
    if isinstance(value, str) and value.strip().isdecimal():
        return int(value)
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, float) and value.is_integer():
        return int(value)
    return None


def _decode_embedding(value: Any, *, base64_requested: bool) -> list[float]:
    # With encoding_format="base64" the SDK hands the base64 string through untouched.
    if isinstance(value, str):
        if not base64_requested:
            msg = "a string vector was returned although encoding_format was float"
            raise TypeError(msg)
        # validate=True so corrupted input raises instead of being silently truncated.
        # Padding is restored only for a completely unpadded value, which Java's
        # decoder accepts too; partial padding such as "AACAPw=" stays invalid, as it
        # is for Java.
        padded = value if "=" in value else value + "=" * (-len(value) % 4)
        floats = array.array("f", base64.b64decode(padded, validate=True))
        if sys.byteorder == "big":
            floats.byteswap()  # the wire format is little-endian float32
        return floats.tolist()
    vector = list(value)
    if any(isinstance(x, bool) or not isinstance(x, int | float) for x in vector):
        msg = "embedding contains non-numeric values"
        raise TypeError(msg)
    return vector


def _order_embeddings(
    data: Sequence[Any], expected: int, *, base64_requested: bool
) -> list[list[float]]:
    """Place each vector at its response ``index``; mirrors the Java connection.

    An item without an index keeps its response position. Every slot must be
    filled exactly once, so out-of-range, duplicated or contradictory indices
    are rejected rather than silently mapped.
    """
    if len(data) != expected:
        msg = f"OpenAI returned {len(data)} embeddings for {expected} input texts."
        raise RuntimeError(msg)
    ordered: list[list[float] | None] = [None] * expected
    for position, item in enumerate(data):
        if item is None:
            msg = f"OpenAI returned a malformed embedding at position {position}."
            raise RuntimeError(msg)
        index = getattr(item, "index", None)
        if isinstance(index, float) and index.is_integer():
            index = int(index)  # an integral float counts, as Jackson does in Java
        if index is None:
            target = position
        elif isinstance(index, int) and not isinstance(index, bool):
            target = index
        else:
            # A present but non-integer index is malformed, not absent.
            msg = (
                f"OpenAI returned a non-integer embedding index {index!r} "
                f"at position {position}."
            )
            raise RuntimeError(msg)
        if not 0 <= target < expected or ordered[target] is not None:
            msg = (
                f"OpenAI returned an unexpected embedding index {target} "
                f"at position {position}."
            )
            raise RuntimeError(msg)
        try:
            ordered[target] = _decode_embedding(
                item.embedding, base64_requested=base64_requested
            )
        except (TypeError, ValueError) as e:
            msg = f"OpenAI returned a malformed embedding at position {position}: {e}"
            raise RuntimeError(msg) from e
    # The size and duplicate checks above guarantee every slot is filled.
    return cast("list[list[float]]", ordered)


class OpenAIEmbeddingModelConnection(BaseEmbeddingModelConnection):
    """Connection to the OpenAI Embeddings API or an OpenAI-compatible server.

    Visit https://platform.openai.com/ to get your API key.

    Parameters are declared in ``OpenAIEmbeddingConnectionConfiguration``.
    Unknown parameters are rejected; error messages name the parameter, not its
    value.

    The framework opens declared connections. When using the connection directly,
    call ``open()`` before ``embed()`` and ``close()`` when done.

    Attributes:
    ----------
    api_key : str
        Required non-blank OpenAI API key. For an OpenAI-compatible server without
        authentication, pass a placeholder such as ``"unused"``.
    base_url : str
        Non-blank base URL of the API (default: https://api.openai.com/v1). Passed
        to the OpenAI SDK without validation; an invalid URL fails when the
        connection is opened or the first request is made. Must not contain
        credentials or other sensitive information, because it may appear in logs
        and error messages.
    timeout : float
        Timeout in seconds for each request attempt, from 0 to 2147483.647; 0
        disables timeouts (default: 30).
    max_retries : int
        Retries after a failed request attempt, from 0 to 2147483647 (default: 3).
    default_headers : Optional[Dict[str, str]]
        Extra HTTP headers sent with every request, such as ``OpenAI-Organization``
        and ``OpenAI-Project``, or headers an OpenAI-compatible gateway needs.
        Names and values must be strings; HTTP rules for them are left to the
        SDK. Our validation errors never show header values. When it does
        not set ``OpenAI-Organization`` or ``OpenAI-Project``, the OpenAI Python
        SDK may send them from ``OPENAI_ORG_ID`` and ``OPENAI_PROJECT_ID``.
    default_query : Optional[Dict[str, str]]
        URL query parameters for every request. ``extra_query`` overrides matching keys.
    """

    api_key: str = Field(
        repr=False,
        description=OpenAIEmbeddingConnectionConfiguration.API_KEY.get_description(),
    )
    base_url: str = Field(
        default=OpenAIEmbeddingConnectionConfiguration.BASE_URL.get_default_value(),
        description=OpenAIEmbeddingConnectionConfiguration.BASE_URL.get_description(),
    )
    timeout: float = Field(
        default=OpenAIEmbeddingConnectionConfiguration.TIMEOUT.get_default_value(),
        description=OpenAIEmbeddingConnectionConfiguration.TIMEOUT.get_description(),
    )
    max_retries: int = Field(
        default=OpenAIEmbeddingConnectionConfiguration.MAX_RETRIES.get_default_value(),
        description=(
            OpenAIEmbeddingConnectionConfiguration.MAX_RETRIES.get_description()
        ),
    )
    default_headers: Dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=(
            OpenAIEmbeddingConnectionConfiguration.DEFAULT_HEADERS.get_description()
        ),
    )
    default_query: Dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=OpenAIEmbeddingConnectionConfiguration.DEFAULT_QUERY.get_description(),
    )

    def __init__(
        self,
        api_key: str,
        base_url: str = DEFAULT_BASE_URL,
        timeout: float = DEFAULT_TIMEOUT,
        max_retries: int = DEFAULT_MAX_RETRIES,
        default_headers: Dict[str, str] | None = None,
        default_query: Dict[str, str] | None = None,
        **kwargs: Any,
    ) -> None:
        """Create a connection from its declared initialization parameters.

        Raises:
            TypeError: If ``api_key`` is not given.
            ValueError: If a parameter is unknown or has an invalid value.
        """
        resource_context = kwargs.pop("resource_context", None)
        options = OpenAIEmbeddingConnectionConfiguration
        config = options.from_arguments(
            {
                options.API_KEY.get_key(): api_key,
                options.BASE_URL.get_key(): base_url,
                options.TIMEOUT.get_key(): timeout,
                options.MAX_RETRIES.get_key(): max_retries,
                options.DEFAULT_HEADERS.get_key(): default_headers,
                options.DEFAULT_QUERY.get_key(): default_query,
                **kwargs,
            }
        )
        super().__init__(
            api_key=config.get(options.API_KEY),
            base_url=config.get(options.BASE_URL),
            timeout=config.get(options.TIMEOUT),
            max_retries=config.get(options.MAX_RETRIES),
            default_headers=config.get(options.DEFAULT_HEADERS),
            default_query=config.get(options.DEFAULT_QUERY),
            resource_context=resource_context,
        )

    _client: OpenAI = PrivateAttr()

    @override
    def open(self) -> None:
        """Create the shared client before requests can run on worker threads."""
        if hasattr(self, "_client"):
            return
        self._client = OpenAI(
            api_key=self.api_key,
            base_url=self.base_url,
            timeout=None if self.timeout == 0 else self.timeout,
            default_headers=self.default_headers,
            default_query=self.default_query,
            max_retries=self.max_retries,
        )

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate embeddings and return OpenAI token usage when available.

        The setup validates and resolves its parameters, including per-call
        overrides, before calling this method. A direct caller supplies resolved
        arguments: ``model``, ``encoding_format`` (``"float"`` when ``None`` or
        omitted; base64 responses are decoded), ``dimensions`` (``None`` or omitted
        sends none), HTTP options, and extra fields such as ``user``. Extras set to
        ``None`` are omitted. Value rules are left to the SDK and OpenAI. The
        connection must be open; an empty batch returns no embeddings without a
        request. Vectors are returned in input order.

        Raises:
            RuntimeError: If the connection is not open.
            ValueError: If an input override or connection option is supplied,
                or ``content`` contains media.
            TypeError: If ``content`` is neither text nor media.
        """
        # Read the client once, so a concurrent close() cannot remove it mid-call.
        client = getattr(self, "_client", None)
        if client is None:
            msg = (
                "OpenAIEmbeddingModelConnection is not open."
                " Call open() before embed()."
            )
            raise RuntimeError(msg)
        text = _text_embedding_input(content, "OpenAI")
        if "input" in kwargs:
            msg = "input is set by embed() and cannot be overridden"
            raise ValueError(msg)
        _reject_connection_options(kwargs)
        model = kwargs.pop("model", None)
        encoding_format = kwargs.pop("encoding_format", None) or DEFAULT_ENCODING_FORMAT
        dimensions = kwargs.pop("dimensions", None)
        http_options = {}
        for key in ("extra_headers", "extra_query"):
            value = kwargs.pop(key, None)
            if value is not None:
                http_options[key] = value
        timeout = kwargs.pop("timeout", None)
        if timeout is not None:
            # Omission inherits the client timeout. None disables it in the SDK.
            http_options["timeout"] = None if timeout == 0 else timeout
        extra_body = {k: v for k, v in kwargs.items() if v is not None}

        if text is None:
            msg = "text must be a string or a sequence of strings, got: None"
            raise TypeError(msg)
        if not isinstance(text, str):
            if isinstance(text, Mapping | set | frozenset):
                msg = f"text must be a string or a sequence of strings, got: {type(text).__name__}"
                raise TypeError(msg)
            text = list(text)  # materialize one-shot iterables before validating
            for position, item in enumerate(text):
                if not isinstance(item, str):
                    msg = f"Text at index {position} is not a string; every input must be a string."
                    raise TypeError(msg)
            if len(text) == 0:
                return EmbeddingResult(embeddings=[], token_usage=None)

        # Create the embedding request
        # The resolved format is always sent, as the Java connection does; a "base64"
        # response is decoded below.
        response = client.embeddings.create(
            model=model,
            input=text,
            encoding_format=encoding_format,
            dimensions=dimensions if dimensions is not None else NOT_GIVEN,
            extra_body=extra_body or None,
            **http_options,
        )

        usage = getattr(response, "usage", None)
        token_usage = None
        if usage is not None:
            prompt_tokens = _usage_count(getattr(usage, "prompt_tokens", None))
            total_tokens = _usage_count(getattr(usage, "total_tokens", None))
            # Embedding requests have no completion tokens, so a missing side of the
            # usage equals the other side (as the DashScope connection does).
            if prompt_tokens is None:
                prompt_tokens = total_tokens
            if prompt_tokens is not None:
                token_usage = EmbeddingTokenUsage(
                    prompt_tokens=int(prompt_tokens),
                    total_tokens=int(
                        total_tokens if total_tokens is not None else prompt_tokens
                    ),
                )

        # A compatible server may answer 200 with no ``data``; report it as a short
        # response rather than a bare TypeError.
        embeddings = _order_embeddings(
            getattr(response, "data", None) or [],
            1 if isinstance(text, str) else len(text),
            base64_requested=encoding_format == "base64",
        )
        return EmbeddingResult(
            embeddings=embeddings[0] if isinstance(text, str) else embeddings,
            token_usage=token_usage,
        )

    @override
    def close(self) -> None:
        """Release the shared client."""
        if hasattr(self, "_client"):
            try:
                self._client.close()
            finally:
                del self._client


class OpenAIEmbeddingModelSetup(BaseEmbeddingModelSetup):
    """Embedding model setup for the OpenAI Embeddings API or a compatible server.

    Parameters are declared in ``OpenAIEmbeddingSetupConfiguration``.
    Unknown top-level setup parameters are rejected. Pass flat overrides to
    ``embed``, for example ``setup.embed("query", user="batch")``. Each override
    replaces just that field for one call. Setting ``dimensions`` or an extra to
    ``None`` omits it from the request. ``additional_kwargs`` is allowed only at
    initialization. The input always comes from ``embed``.

    Attributes:
    ----------
    connection : str
        Required non-blank name of the referenced connection.
    model : str
        Required non-blank embedding model name, such as text-embedding-3-small;
        an ``additional_kwargs`` entry named model may supply or override it.
    encoding_format : str
        ``"float"`` or ``"base64"``; base64 responses are decoded
        (default: "float").
    dimensions : Optional[int]
        Number of dimensions of the output embeddings, from 1 to 2147483647. Only
        text-embedding-3 and later models support it; omitted uses the model
        default.
    extra_headers : Optional[Dict[str, str]]
        HTTP headers that override matching connection defaults.
    extra_query : Optional[Dict[str, str]]
        Additional URL query parameters.
    timeout : Optional[float]
        Override the connection timeout in seconds. Zero disables timeouts.
    additional_kwargs : Dict[str, Any]
        Overrides for named parameters and extra request body fields such as
        ``user``. Extra fields set to ``None`` are omitted.
    """

    _setup_configuration: ClassVar[type[OpenAIEmbeddingSetupConfiguration]] = (
        OpenAIEmbeddingSetupConfiguration
    )

    model: str = Field(
        description=OpenAIEmbeddingSetupConfiguration.MODEL.get_description(),
    )
    encoding_format: str = Field(
        default=OpenAIEmbeddingSetupConfiguration.ENCODING_FORMAT.get_default_value(),
        description=OpenAIEmbeddingSetupConfiguration.ENCODING_FORMAT.get_description(),
    )
    extra_headers: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=OpenAIEmbeddingSetupConfiguration.EXTRA_HEADERS.get_description(),
    )
    extra_query: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=OpenAIEmbeddingSetupConfiguration.EXTRA_QUERY.get_description(),
    )
    timeout: float | None = Field(
        default=None,
        description=OpenAIEmbeddingSetupConfiguration.TIMEOUT.get_description(),
    )
    dimensions: int | None = Field(
        default=None,
        description=OpenAIEmbeddingSetupConfiguration.DIMENSIONS.get_description(),
    )

    def __init__(
        self,
        *,
        connection: str,
        model: str | None = None,
        encoding_format: str = DEFAULT_ENCODING_FORMAT,
        dimensions: int | None = None,
        extra_headers: dict[str, str] | None = None,
        extra_query: dict[str, str] | None = None,
        timeout: float | None = None,
        additional_kwargs: Dict[str, Any] | object = _UNSET,
        **kwargs: Any,
    ) -> None:
        """Create a setup from its declared initialization parameters.

        ``model`` is required, but may be given as an ``additional_kwargs`` entry
        instead, which then overrides the named parameter.

        Raises:
            TypeError: If ``connection`` is not given.
            ValueError: If ``model`` is given neither as a parameter nor in
                ``additional_kwargs``, or a parameter is unknown or has an invalid
                value.
        """
        if additional_kwargs is not _UNSET:
            kwargs["additional_kwargs"] = additional_kwargs
        super().__init__(
            connection=connection,
            model=model,
            encoding_format=encoding_format,
            dimensions=dimensions,
            extra_headers=extra_headers,
            extra_query=extra_query,
            timeout=timeout,
            **kwargs,
        )
