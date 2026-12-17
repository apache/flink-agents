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
from typing import Any, ClassVar, Dict, Sequence, cast

from openai import NOT_GIVEN, OpenAI
from pydantic import Field, PrivateAttr
from typing_extensions import Self, override

from flink_agents.api.api_versions import V1_0_0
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
from flink_agents.api.stability import stable

DEFAULT_TIMEOUT = 30.0
DEFAULT_BASE_URL = "https://api.openai.com/v1"
DEFAULT_MAX_RETRIES = 3
DEFAULT_ENCODING_FORMAT = "float"
# The OpenAI client times out at once for timeouts near 2**32 milliseconds.
MAX_TIMEOUT_SECONDS = 2_147_483.647
# Integer options share the range of the Java int options.
MAX_INT = 2_147_483_647
_UNSET = object()


def _check_strings(arguments: Mapping[str, Any], *options: ResourceOption) -> None:
    """Reject non-string or blank values without echoing them, as with the API key."""
    for option in options:
        value = arguments.get(option.get_key())
        if value is not None and (not isinstance(value, str) or not value.strip()):
            msg = f"{option.get_key()}: expected a non-blank string"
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
        description=(
            "OpenAI API key; must be non-blank. For an OpenAI-compatible server"
            ' without authentication, pass a placeholder such as "unused".'
        ),
    )
    BASE_URL: ClassVar[ResourceOption[str]] = ResourceOption(
        "base_url",
        str,
        DEFAULT_BASE_URL,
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
    ORGANIZATION: ClassVar[ResourceOption[str]] = ResourceOption(
        "organization",
        str,
        description="OpenAI organization ID sent with each request.",
    )
    PROJECT: ClassVar[ResourceOption[str]] = ResourceOption(
        "project",
        str,
        description="OpenAI project ID sent with each request.",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Parse the connection arguments, rejecting unknown parameters.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        _check_strings(
            arguments, self.API_KEY, self.BASE_URL, self.ORGANIZATION, self.PROJECT
        )
        super().__init__(arguments)


@stable(since=V1_0_0)
class OpenAIEmbeddingSetupConfiguration(BaseEmbeddingModelSetupConfiguration):
    """Initialization parameters for ``OpenAIEmbeddingModelSetup``.

    The ``connection`` option is inherited from
    ``BaseEmbeddingModelSetupConfiguration``. Entries of ``additional_kwargs``
    named ``model``, ``encoding_format``, ``dimensions``, or ``user`` override the
    named parameters and are validated like them; an ``input`` entry is rejected.
    """

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.OPENAI_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        required=True,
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
    USER: ClassVar[ResourceOption[str]] = ResourceOption(
        "user",
        str,
        description="End-user identifier sent to OpenAI; omitted sends none.",
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        {},
        description=(
            "Additional OpenAI request body parameters overriding named setup"
            " parameters."
        ),
    )

    # Named request parameters; additional_kwargs entries override them.
    _MODEL_KEYS = ("model", "encoding_format", "dimensions", "user")

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate the effective parameters after applying OpenAI overrides.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        merged = self._merge_model_parameters(arguments)
        model = merged.get(self.MODEL.get_key())
        if model is not None and not isinstance(model, str):
            msg = f"{self.MODEL.get_key()}: expected a string"
            raise ValueError(msg)
        _check_strings(merged, self.USER)
        super().__init__(merged)
        if not self.get(self.MODEL).strip():
            msg = "Embedding model setup model must not be blank."
            raise ValueError(msg)
        extras = self.get(self.ADDITIONAL_KWARGS)
        if any(not isinstance(key, str) for key in extras):
            msg = "additional_kwargs: expected string keys"
            raise ValueError(msg)
        if "input" in extras:
            msg = "additional_kwargs: 'input' is set by embed() and cannot be overridden"
            raise ValueError(msg)

    @classmethod
    def _for_request(cls, parameters: Mapping[str, Any]) -> Self:
        """Parse the parameters of one request by the same rules as the setup's."""
        unknown = parameters.keys() - {*cls._MODEL_KEYS, "additional_kwargs"}
        if unknown:
            # Name only the keys; a value may be a credential.
            msg = f"Unknown embedding parameters: {sorted(unknown)}"
            raise ValueError(msg)
        return cls({**parameters, cls.CONNECTION.get_key(): "request"})

    @classmethod
    def _merge_model_parameters(cls, arguments: Mapping[str, Any]) -> Mapping[str, Any]:
        raw = arguments.get(cls.ADDITIONAL_KWARGS.get_key())
        if not isinstance(raw, Mapping):
            return arguments
        extras = dict(raw)
        merged = dict(arguments)
        for key in cls._MODEL_KEYS:
            if key in extras:
                merged[key] = extras.pop(key)
        merged[cls.ADDITIONAL_KWARGS.get_key()] = extras
        return merged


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
    Unknown parameters are rejected.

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
    organization : Optional[str]
        Non-blank OpenAI organization ID sent with each request. When omitted, the
        OpenAI SDK reads ``OPENAI_ORG_ID`` from the environment.
    project : Optional[str]
        Non-blank OpenAI project ID sent with each request. When omitted, the
        OpenAI SDK reads ``OPENAI_PROJECT_ID`` from the environment.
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
    organization: str | None = Field(
        default=None,
        description=(
            OpenAIEmbeddingConnectionConfiguration.ORGANIZATION.get_description()
        ),
    )
    project: str | None = Field(
        default=None,
        description=OpenAIEmbeddingConnectionConfiguration.PROJECT.get_description(),
    )

    def __init__(
        self,
        api_key: str,
        base_url: str = DEFAULT_BASE_URL,
        timeout: float = DEFAULT_TIMEOUT,
        max_retries: int = DEFAULT_MAX_RETRIES,
        organization: str | None = None,
        project: str | None = None,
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
                options.ORGANIZATION.get_key(): organization,
                options.PROJECT.get_key(): project,
                **kwargs,
            }
        )
        super().__init__(
            api_key=config.get(options.API_KEY),
            base_url=config.get(options.BASE_URL),
            timeout=config.get(options.TIMEOUT),
            max_retries=config.get(options.MAX_RETRIES),
            organization=config.get(options.ORGANIZATION),
            project=config.get(options.PROJECT),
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
            # When unset, the SDK may read OPENAI_ORG_ID / OPENAI_PROJECT_ID.
            organization=self.organization,
            project=self.project,
            max_retries=self.max_retries,
        )

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate embeddings and return OpenAI token usage when available.

        Accepted keyword arguments are those of ``OpenAIEmbeddingSetupConfiguration``,
        which the setup supplies and per-call arguments override key by key:

        - ``model``: required non-blank string.
        - ``encoding_format``: ``"float"`` or ``"base64"``; omitted uses ``"float"``
          and ``None`` is rejected; base64 responses are decoded.
        - ``dimensions``: integer from 1 to 2147483647; ``None`` or omitted sends
          none.
        - ``user``: non-blank string; ``None`` or omitted sends none.
        - ``additional_kwargs``: mapping with string keys whose entries are sent as
          extra request body properties, entries with a ``None`` value omitted.
          Entries named ``model``, ``encoding_format``, ``dimensions``, or ``user``
          override those arguments, and ``input`` is rejected. A per-call mapping
          replaces the setup's other entries; ``None`` is rejected.

        Other keyword arguments are rejected; pass provider-specific request fields
        in ``additional_kwargs``. Arguments are validated before any request, also
        for an empty batch, which returns no embeddings without a request. Vectors
        are returned in input order.

        Raises:
            ValueError: If a keyword argument is unknown, missing, or has an invalid
                value, or ``content`` contains media.
            TypeError: If ``content`` is neither text nor media.
        """
        text = _text_embedding_input(content, "OpenAI")
        options = OpenAIEmbeddingSetupConfiguration
        config = options._for_request(kwargs)
        encoding_format = config.get(options.ENCODING_FORMAT)
        dimensions = config.get(options.DIMENSIONS)
        user = config.get(options.USER)
        extras = config.get(options.ADDITIONAL_KWARGS)
        extra_body = {k: v for k, v in extras.items() if v is not None}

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
        response = self._client.embeddings.create(
            model=config.get(options.MODEL),
            input=text,
            encoding_format=encoding_format,
            dimensions=dimensions if dimensions is not None else NOT_GIVEN,
            user=user if user is not None else NOT_GIVEN,
            extra_body=extra_body or None,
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
    Unknown parameters are rejected. Per-call keyword arguments override these
    key by key, so a per-call ``additional_kwargs`` mapping replaces the setup's
    mapping, except that entries which set a named parameter stay in effect until
    that parameter is overridden.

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
    user : Optional[str]
        Non-blank end-user identifier sent to OpenAI; omitted sends none.
    additional_kwargs : Dict[str, Any]
        Mapping with string keys whose entries are sent as extra request body
        properties, entries with a ``None`` value omitted. Entries named model,
        encoding_format, dimensions, or user override the named parameters, and
        ``input`` is rejected (default: empty).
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
    dimensions: int | None = Field(
        default=None,
        description=OpenAIEmbeddingSetupConfiguration.DIMENSIONS.get_description(),
    )
    user: str | None = Field(
        default=None,
        description=OpenAIEmbeddingSetupConfiguration.USER.get_description(),
    )
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=OpenAIEmbeddingSetupConfiguration.ADDITIONAL_KWARGS.get_default_value,
        description=OpenAIEmbeddingSetupConfiguration.ADDITIONAL_KWARGS.get_description(),
    )

    def __init__(
        self,
        *,
        connection: str,
        model: str | None = None,
        encoding_format: str = DEFAULT_ENCODING_FORMAT,
        dimensions: int | None = None,
        user: str | None = None,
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
            user=user,
            **kwargs,
        )

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return the OpenAI request parameters of this setup.

        ``model`` and ``encoding_format``, ``dimensions`` and ``user`` when set, and
        a copy of ``additional_kwargs`` when it is not empty.
        """
        parameters: Dict[str, Any] = {}
        for key in OpenAIEmbeddingSetupConfiguration._MODEL_KEYS:
            value = getattr(self, key)
            if value is not None:
                parameters[key] = value
        if self.additional_kwargs:
            parameters["additional_kwargs"] = dict(self.additional_kwargs)
        return parameters
