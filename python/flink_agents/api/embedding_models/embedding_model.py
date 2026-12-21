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
from abc import ABC, abstractmethod
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Annotated, Any, ClassVar, Dict, Generic, Sequence, TypeVar, cast

from pydantic import (
    ConfigDict,
    Field,
    ValidationError,
    field_validator,
    model_validator,
)
from typing_extensions import override

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import (
    DataContentBlock,
    MediaBlock,
    TextBlock,
    UnsupportedContentBlockError,
)
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import (
    Experimental,
    Stable,
    experimental,
    internal,
    stable,
)

EmbeddingContent = Annotated[
    str | DataContentBlock | Sequence[str | DataContentBlock],
    Stable(since=V1_0_0),
]
EmbeddingValue = TypeVar("EmbeddingValue", list[float], list[list[float]])


@internal
def _text_embedding_input(
    content: EmbeddingContent, provider: str
) -> str | Sequence[str]:
    """Project text blocks onto a text-only provider's existing input contract."""

    def require_text(item: str | DataContentBlock) -> str:
        if isinstance(item, TextBlock):
            return item.text
        if isinstance(item, MediaBlock):
            raise UnsupportedContentBlockError.for_block(
                provider, item, "the embedding model accepts only text"
            )
        if isinstance(item, str):
            return item
        msg = "Each embedding input must be a string or a data content block"
        raise TypeError(msg)

    if isinstance(content, str | TextBlock | MediaBlock):
        return require_text(content)
    if isinstance(content, Sequence) and any(
        isinstance(item, TextBlock | MediaBlock) for item in content
    ):
        return [require_text(item) for item in content]
    return cast("Sequence[str]", content)


@stable(since=V1_0_0)
@dataclass(frozen=True)
class EmbeddingTokenUsage:
    """Token usage reported by an embedding provider."""

    prompt_tokens: int = 0
    total_tokens: int = 0


@stable(since=V1_0_0)
@dataclass(frozen=True)
class EmbeddingResult(Generic[EmbeddingValue]):
    """Embedding provider result with optional token usage metadata."""

    embeddings: EmbeddingValue
    token_usage: EmbeddingTokenUsage | None = None


@stable(since=V1_0_0)
class BaseEmbeddingModelConnection(Resource, ABC):
    """Base abstract class for an embedding model connection.

    Responsible for managing model service connection configurations.
    Specific implementations can add their own connection parameters like:
    - Service address (base_url) for remote services
    - API key (api_key) for authenticated services
    - Authentication information, timeouts, etc.

    Provides the basic embedding interface for direct communication with model services.

    One connection can be shared in multiple embedding model setup.
    """

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        """Return resource type of class."""
        return ResourceType.EMBEDDING_MODEL_CONNECTION

    @abstractmethod
    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate a vector per input.

        Args:
            content: A string or data content block, or a batch of independent inputs.
                The selected model determines which media it accepts.
            **kwargs: Provider-specific parameters passed to the embedding service.

        Returns:
            A result containing one vector for a single input, or a list of vectors
            in batch input order, and optional provider token usage.
        """


def _check_request_keys(keys: Iterable[str]) -> None:
    for key in keys:
        if not isinstance(key, str):
            msg = "additional_kwargs: expected string keys"
            raise ValueError(msg)  # noqa: TRY004 - Pydantic validation failure
        if key == "additional_kwargs":
            msg = "additional_kwargs is only allowed at the top level of setup initialization."
            raise ValueError(msg)
        if key in {"connection", "resource_context", "self", "content", "input"}:
            msg = f"Embedding parameters cannot override {key}"
            raise ValueError(msg)


@stable(since=V1_0_0)
class BaseEmbeddingModelSetupConfiguration(ResourceConfiguration):
    """Common embedding model setup parameters.

    Provider configurations inherit these declarations and add their own options
    and ``RESOURCE_NAME``. This shared configuration does not identify a concrete
    resource. Providers declare ``model`` as a string option with a ``NonBlank``
    constraint and their own default or requiredness.
    """

    CONNECTION: ClassVar[ResourceOption[str]] = ResourceOption(
        "connection",
        str,
        required=True,
        description="Referenced embedding model connection resource name.",
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        {},
        description="Additional embedding parameters supplied at setup initialization.",
    )
    OPTIONS: Annotated[ClassVar[tuple[str, ...]], Experimental(since=V1_0_0)] = ()
    """Non-reserved resource option keys exposed on the setup, including the model."""

    # TODO: Remove once OpenAI, Ollama and DashScope use the shared request options.
    _handles_additional_kwargs: ClassVar[bool] = False

    @classmethod
    def _apply_additional_kwargs(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        merged = dict(arguments)
        key = cls.ADDITIONAL_KWARGS.get_key()
        raw = merged.get(key, {})
        if not isinstance(raw, Mapping):
            msg = f"{key}: expected a mapping"
            raise ValueError(msg)  # noqa: TRY004 - Pydantic validation failure
        _check_request_keys(raw)
        extras = dict(raw)
        for name in cls.OPTIONS:
            if name in extras:
                merged[name] = extras.pop(name)
        merged[key] = extras
        # Only at initialization can a null model select the provider default.
        if "model" in cls.OPTIONS and merged.get("model") is None:
            merged.pop("model", None)
        return merged

    @classmethod
    @experimental(since=V1_0_0)
    def parse_parameters(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Parse only the declared request options supplied for this call."""
        _check_request_keys(arguments)
        named = {key: arguments[key] for key in cls.OPTIONS if key in arguments}
        if not named:
            return dict(arguments)
        try:
            return {**arguments, **cls._parse_partial_arguments(named)}
        except ValidationError as exc:
            # Conversion errors may quote input values. Expose only the option rule.
            error = exc.errors(include_input=False)[0]
            key = str(error["loc"][0])
            msg = str(error.get("ctx", {}).get("error", ""))
            if named[key] is None:
                msg = f"{key}: explicit null is not allowed"
            elif not msg.startswith(f"{key}:"):
                msg = f"{key}: invalid value"
            raise ValueError(msg) from None

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Parse all supplied arguments, rejecting keys the configuration lacks.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        # Strings would otherwise be converted from any value; a resource reference
        # must not silently accept a number as a name.
        connection = arguments.get(self.CONNECTION.get_key())
        if connection is not None and not isinstance(connection, str):
            msg = f"{self.CONNECTION.get_key()}: expected a string"
            raise ValueError(msg)
        if self.OPTIONS:
            _check_request_keys(self.OPTIONS)
            arguments = self._apply_additional_kwargs(arguments)
        elif (
            not self._handles_additional_kwargs
            and self.ADDITIONAL_KWARGS.get_key() in arguments
        ):
            msg = "additional_kwargs is not supported by this embedding setup."
            raise ValueError(msg)
        super().__init__(arguments)
        if self.OPTIONS:
            declared = self._as_arguments()
            for key in self.OPTIONS:
                if key not in declared:
                    msg = f"Undeclared resource option: {key}"
                    raise ValueError(msg)
        if not self.get(self.CONNECTION).strip():
            msg = "Embedding model setup connection must not be blank."
            raise ValueError(msg)


@stable(since=V1_0_0)
class BaseEmbeddingModelSetup(Resource, ABC):
    """Base abstract class for an embedding model setup.

    Responsible for managing embedding model configurations, such as:
    - Connection to embedding model service (connection)
    - Model name (model)

    Each setup must have a model. Concrete implementations may use a default
    when the user does not specify one.
    """

    # Setup errors must not include unrelated provider extras from the input map.
    model_config = ConfigDict(hide_input_in_errors=True)

    connection: str | BaseEmbeddingModelConnection = Field(
        description="The referenced connection."
    )
    model: str = Field(description="Name of the embedding model to use.")
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=dict,
        exclude=True,
        description=BaseEmbeddingModelSetupConfiguration.ADDITIONAL_KWARGS.get_description(),
    )

    # Provider setups that declare their parameters set this to their configuration;
    # construction then parses and validates every argument through it.
    _setup_configuration: ClassVar[
        type[BaseEmbeddingModelSetupConfiguration] | None
    ] = None

    @model_validator(mode="before")
    @classmethod
    def _parse_setup_options(cls, values: Any) -> Any:
        config = cls._setup_configuration
        if config is None:
            return values
        parsed = config._parse_resource_arguments(values)
        for key in config.OPTIONS:
            if key not in cls.model_fields:
                msg = f"Missing embedding setup field for request option: {key}"
                raise ValueError(msg)
        return parsed

    @field_validator("model")
    @classmethod
    def _validate_legacy_model(cls, value: str) -> str:
        """Check setups that do not yet validate the model through a request option."""
        if cls._setup_configuration is not None and cls._setup_configuration.OPTIONS:
            return value
        if not value.strip():
            msg = "Embedding model setup model must not be blank."
            raise ValueError(msg)
        return value

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        """Return resource type of class."""
        return ResourceType.EMBEDDING_MODEL

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return a fresh flat map of request options and provider extras."""
        config = self._setup_configuration
        if config is None or not config.OPTIONS:
            raise NotImplementedError
        parameters = self.additional_kwargs.copy()
        for key in config.OPTIONS:
            value = getattr(self, key)
            if value is not None:
                parameters[key] = value
        return parameters

    def _resolve_parameters(self, overrides: Mapping[str, Any]) -> dict[str, Any]:
        """Resolve one request before provider-specific combination checks."""
        config = self._setup_configuration
        if overrides and config is not None and config.OPTIONS:
            overrides = config.parse_parameters(overrides)
        return {**self.model_kwargs, **overrides}

    @override
    def open(self) -> None:
        self.connection = cast(
            "BaseEmbeddingModelConnection",
            self.resource_context.get_resource(
                self.connection, ResourceType.EMBEDDING_MODEL_CONNECTION
            ),
        )

    @internal
    def _get_connection(self) -> BaseEmbeddingModelConnection:
        if not isinstance(self.connection, BaseEmbeddingModelConnection):
            err_msg = f"Expect BaseEmbeddingModelConnection, but is {self.connection.__class__.__name__}"
            raise TypeError(err_msg)
        return self.connection

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate a vector per input using this setup.

        Args:
            content: A string or data content block, or a batch of independent inputs.
            **kwargs: Flat overrides for this call only. Setups declaring request
                options accept ``additional_kwargs`` only at initialization.
                Explicit ``None`` clears a nullable option.

        Returns:
            A result containing one vector for a single input, or a list of vectors
            in batch input order, and optional provider token usage.
        """
        parameters = self._resolve_parameters(kwargs)
        return self._get_connection().embed(content, **parameters)
