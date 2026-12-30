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
import math
from collections.abc import Mapping
from typing import Any, ClassVar, Dict

from ollama import Client
from pydantic import Field
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.configuration import NonBlank, NumericRange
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
from flink_agentic_streams.api.stability import experimental, stable

DEFAULT_TIMEOUT = 60.0
DEFAULT_MODEL = "nomic-embed-text"
_UNSET = object()


def _close_ollama_client(client: Client) -> None:
    """Close an Ollama SDK client or its underlying ``httpx.Client``."""
    close = getattr(client, "close", None)
    if callable(close):
        close()
        return
    http_client = getattr(client, "_client", None)
    if http_client is not None:
        http_client.close()


def _check_keep_alive(keep_alive: Any) -> None:
    """Require None, a string, or a finite number; Ollama validates durations."""
    if keep_alive is None:
        return
    if (
        isinstance(keep_alive, bool)
        or not isinstance(keep_alive, float | int | str)
        or (isinstance(keep_alive, float) and not math.isfinite(keep_alive))
    ):
        msg = "keep_alive: expected a duration string or number of seconds"
        raise ValueError(msg)


@stable(since=V1_0_0)
class OllamaEmbeddingConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for ``OllamaEmbeddingModelConnection``."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.OLLAMA_CONNECTION

    HOST: ClassVar[ResourceOption[str]] = ResourceOption(
        "host",
        str,
        required=True,
        description="Base URL of the Ollama server.",
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "timeout",
        float,
        DEFAULT_TIMEOUT,
        constraint=NumericRange.greater_than(0.0),
        description="Request timeout in seconds.",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Parse the connection arguments, rejecting unknown parameters.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        super().__init__(arguments)
        if not self.get(self.HOST):
            msg = f"{self.HOST.get_key()}: expected a non-empty URL"
            raise ValueError(msg)


@stable(since=V1_0_0)
class OllamaEmbeddingSetupConfiguration(BaseEmbeddingModelSetupConfiguration):
    """Initialization parameters for ``OllamaEmbeddingModelSetup``.

    Entries of ``additional_kwargs`` named ``model``, ``truncate``, or ``keep_alive``
    override the named parameters before validation. An omitted or ``None`` setup
    model uses ``nomic-embed-text``.
    """

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.OLLAMA_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        DEFAULT_MODEL,
        constraint=NonBlank(),
        description="Ollama embedding model name. Null at setup uses the default.",
    )
    TRUNCATE: ClassVar[ResourceOption[bool]] = ResourceOption(
        "truncate",
        bool,
        True,
        description=(
            "Whether Ollama truncates inputs that exceed the model's context length;"
            " if false, such inputs fail."
        ),
    )
    KEEP_ALIVE: ClassVar[ResourceOption[object]] = ResourceOption(
        "keep_alive",
        object,
        description=(
            "Duration string or finite number of seconds to keep the model loaded;"
            " null uses the server default."
        ),
    )
    OPTIONS = (MODEL, TRUNCATE, KEEP_ALIVE)

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate the effective parameters after applying Ollama overrides.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        super().__init__(arguments)
        _check_keep_alive(self.get(self.KEEP_ALIVE))

    @classmethod
    @experimental(since=V1_0_0)
    def parse_parameters(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Parse flat overrides and validate any supplied Ollama duration."""
        parameters = super().parse_parameters(arguments)
        _check_keep_alive(parameters.get(cls.KEEP_ALIVE.get_key()))
        return parameters


class OllamaEmbeddingModelConnection(BaseEmbeddingModelConnection):
    """Ollama Embedding Model Connection which manages connection to Ollama server.

    Visit https://ollama.com/ to download and install Ollama.

    Run `ollama serve` to start a server.

    Run `ollama pull <model_name>` to download an embedding model
    (e.g. nomic-embed-text, all-minilm, etc) to run.

    Parameters are declared in ``OllamaEmbeddingConnectionConfiguration``.
    Unknown parameters are rejected.

    Attributes:
    ----------
    host : str
        Required URL of the Ollama server, such as ``http://localhost:11434``.
        Passed to the ``ollama`` client without validation; an invalid URL fails,
        or may be normalized by the client, when the first request is made. Must
        not contain credentials or other sensitive information, because it may
        appear in logs and error messages.
    timeout : float
        Timeout in seconds for requests to the Ollama server; greater than 0
        (default: 60).
    """

    host: str = Field(
        min_length=1,
        description=OllamaEmbeddingConnectionConfiguration.HOST.get_description(),
    )
    timeout: float = Field(
        default=OllamaEmbeddingConnectionConfiguration.TIMEOUT.get_default_value(),
        description=OllamaEmbeddingConnectionConfiguration.TIMEOUT.get_description(),
    )

    __client: Client = None

    def __init__(
        self,
        host: str,
        timeout: float = DEFAULT_TIMEOUT,
        **kwargs: Any,
    ) -> None:
        """Create a connection from its declared initialization parameters.

        Raises:
            TypeError: If ``host`` is not given.
            ValueError: If a parameter is unknown or has an invalid value.
        """
        resource_context = kwargs.pop("resource_context", None)
        options = OllamaEmbeddingConnectionConfiguration
        config = options.from_arguments(
            {
                options.HOST.get_key(): host,
                options.TIMEOUT.get_key(): timeout,
                **kwargs,
            }
        )
        super().__init__(
            host=config.get(options.HOST),
            timeout=config.get(options.TIMEOUT),
            resource_context=resource_context,
        )

    @property
    def client(self) -> Client:
        """Return ollama client."""
        if self.__client is None:
            self.__client = Client(host=self.host, timeout=self.timeout)
        return self.__client

    @override
    def close(self) -> None:
        """Close the underlying Ollama HTTP client."""
        if self.__client is not None:
            try:
                _close_ollama_client(self.__client)
            finally:
                self.__client = None

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate vectors for one text input or an ordered batch.

        The ``model`` keyword argument must be a non-blank string. ``truncate`` must be
        a bool. ``keep_alive`` must be an Ollama duration string or a finite number of
        seconds; Ollama validates the duration itself. An omitted ``truncate`` sends
        ``True``. Only a direct connection call may pass ``truncate=None`` to use
        the server default. An omitted or ``None`` ``keep_alive`` also uses the
        server default. Pass model options as flat keyword arguments. Default
        models are supplied by the setup.
        """
        text = _text_embedding_input(content, "Ollama")
        # Extract specific parameters
        model = kwargs.pop("model", None)
        if not isinstance(model, str) or not model.strip():
            msg = "Ollama embedding requires a non-blank 'model' argument."
            raise ValueError(msg)
        keep_alive = kwargs.pop("keep_alive", None)
        _check_keep_alive(keep_alive)
        truncate = kwargs.pop("truncate", True)
        if truncate is not None and not isinstance(truncate, bool):
            msg = f"truncate: expected a bool, got {type(truncate).__name__}"
            raise ValueError(msg)

        # Remaining kwargs become options for the model
        response = self.client.embed(
            model=model,
            input=text,
            truncate=truncate,
            keep_alive=keep_alive,
            options=kwargs,
        )

        embeddings = [list(embedding) for embedding in response.embeddings]
        count = response.prompt_eval_count
        usage = (
            EmbeddingTokenUsage(prompt_tokens=count, total_tokens=count)
            if count is not None
            else None
        )
        return EmbeddingResult(
            embeddings[0] if isinstance(text, str) else embeddings, usage
        )


class OllamaEmbeddingModelSetup(BaseEmbeddingModelSetup):
    """Ollama embedding model setup which manages embedding configuration
    and will internally call ollama embedding model connection to generate embeddings.

    Parameters are declared in ``OllamaEmbeddingSetupConfiguration``. Unknown
    top-level setup parameters are rejected. Pass overrides directly to ``embed``,
    for example ``setup.embed("query", truncate=False, num_ctx=2048)``, not in
    ``additional_kwargs``. Only the supplied fields change for that call.
    ``keep_alive=None`` uses the server default; ``model`` and ``truncate``
    cannot be ``None`` on a call.

    Attributes:
    ----------
    connection : str
        Required non-blank name of the referenced connection.
    model : str
        Non-blank embedding model name (omitted or ``None`` at setup:
        nomic-embed-text).
    truncate : bool
        Whether Ollama truncates inputs that exceed the model's context length;
        if false, such inputs fail (default: True; ``None`` is not allowed).
    keep_alive : float | int | str | None
        How long the model stays loaded after a request, as an Ollama duration
        string such as ``"5m"`` or ``"-1m"`` or a finite number of
        seconds. Omitted or ``None`` uses the Ollama server default.
    additional_kwargs : Dict[str, Any]
        Additional Ollama parameters sent with each request, such as num_ctx.
        Entries named model, truncate, or keep_alive override the named
        parameters (default: empty).
    """

    _setup_configuration: ClassVar[type[OllamaEmbeddingSetupConfiguration]] = (
        OllamaEmbeddingSetupConfiguration
    )

    model: str = Field(
        default=OllamaEmbeddingSetupConfiguration.MODEL.get_default_value(),
        description=OllamaEmbeddingSetupConfiguration.MODEL.get_description(),
    )
    truncate: bool = Field(
        default=OllamaEmbeddingSetupConfiguration.TRUNCATE.get_default_value(),
        description=OllamaEmbeddingSetupConfiguration.TRUNCATE.get_description(),
    )
    keep_alive: int | float | str | None = Field(
        default=OllamaEmbeddingSetupConfiguration.KEEP_ALIVE.get_default_value(),
        description=OllamaEmbeddingSetupConfiguration.KEEP_ALIVE.get_description(),
    )

    def __init__(
        self,
        *,
        connection: str,
        model: str | None = None,
        truncate: bool = OllamaEmbeddingSetupConfiguration.TRUNCATE.get_default_value(),
        keep_alive: float | str | None = None,
        additional_kwargs: Dict[str, Any] | object = _UNSET,
        **kwargs: Any,
    ) -> None:
        """Create a setup from its declared initialization parameters.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        if additional_kwargs is not _UNSET:
            kwargs["additional_kwargs"] = additional_kwargs
        super().__init__(
            connection=connection,
            model=model,
            truncate=truncate,
            keep_alive=keep_alive,
            **kwargs,
        )
