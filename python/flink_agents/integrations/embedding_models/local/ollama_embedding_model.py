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

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.configuration import NumericRange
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

DEFAULT_TIMEOUT = 60.0
# Largest accepted timeout, one day in seconds.
MAX_TIMEOUT_SECONDS = 86_400.0
DEFAULT_MODEL = "nomic-embed-text"
_UNSET = object()


def _check_keep_alive(keep_alive: Any) -> None:
    """Require None, a non-blank duration string, or a finite number of seconds."""
    if keep_alive is None:
        return
    if isinstance(keep_alive, str):
        if not keep_alive.strip():
            msg = "keep_alive: expected a non-blank duration"
            raise ValueError(msg)
        return
    if (
        isinstance(keep_alive, bool)
        or not isinstance(keep_alive, float | int)
        or not _is_finite(keep_alive)
    ):
        msg = "keep_alive: expected a duration string or number of seconds"
        raise ValueError(msg)


def _is_finite(value: float | int) -> bool:
    """Return whether ``value`` is finite as a double; larger integers are not."""
    try:
        return math.isfinite(value)
    except OverflowError:
        return False


# The host rule in _is_valid_host_url is duplicated in
# OllamaEmbeddingConnectionConfiguration.java;
# keep both copies identical so the same host is accepted in Python and Java.
_HEX_DIGITS = frozenset("0123456789abcdefABCDEF")
_DECIMAL_DIGITS = frozenset("0123456789")
_ALPHA = frozenset("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ")
_LABEL_CHARS = _ALPHA | _DECIMAL_DIGITS | {"-"}
_SEGMENT_CHARS = _ALPHA | _DECIMAL_DIGITS | frozenset("-._~!$&'()*+,;=:")


def _is_valid_host_url(host: str) -> bool:
    """Return whether ``host`` is an explicit http(s) URL naming a server.

    The URL needs a lowercase ``http://`` or ``https://`` scheme; a host name,
    optionally ending in a dot, of dot-separated labels of letters, digits and
    inner hyphens (no underscores; not only digits and dots; not a ``0x``
    hexadecimal number; with several labels the last one starts with a letter),
    an IPv4 address, or a bracketed IPv6 address without a zone id; an optional
    port from 1 to 65535; and an optional path, which may end with one ``/``,
    without empty, ``.`` or ``..`` segments. It must be ASCII and may not
    contain whitespace, ``@``, a query or a fragment; path characters must be
    URL path characters or ``%XX`` escapes.
    """
    for ch in host:
        if ch < "!" or ch > "~" or ch in "?#@":
            return False
    if host.startswith("http://"):
        rest = host[7:]
    elif host.startswith("https://"):
        rest = host[8:]
    else:
        return False
    slash = rest.find("/")
    authority = rest if slash < 0 else rest[:slash]
    path = "" if slash < 0 else rest[slash:]
    if authority.startswith("["):
        close = authority.find("]")
        if close < 0 or not _is_ipv6(authority[1:close]):
            return False
        port = authority[close + 1 :]
    else:
        colon = authority.find(":")
        name = authority if colon < 0 else authority[:colon]
        if not _is_ipv4(name) and not _is_host_name(name):
            return False
        port = "" if colon < 0 else authority[colon:]
    if port and not _is_port(port):
        return False
    return _is_path(path)


def _is_path(path: str) -> bool:
    """Return whether ``path`` is empty or ``/``-separated segments.

    The path may end with one ``/``. A segment may not be empty, ``.`` or
    ``..``, even percent-encoded.
    """
    if not path:
        return True
    segments = path[1:].split("/")
    if not segments[-1]:
        segments = segments[:-1]
    for segment in segments:
        decoded_dots = segment.lower().replace("%2e", ".")
        if (
            not segment
            or not _has_only(segment, _SEGMENT_CHARS)
            or decoded_dots == "."
            or decoded_dots == ".."
        ):
            return False
    return True


def _has_only(text: str, allowed: frozenset[str]) -> bool:
    """Return whether ``text`` holds only ``allowed`` characters and ``%XX``."""
    i = 0
    while i < len(text):
        if text[i] == "%":
            escape = text[i + 1 : i + 3]
            if len(escape) != 2 or not all(ch in _HEX_DIGITS for ch in escape):
                return False
            i += 3
        elif text[i] in allowed:
            i += 1
        else:
            return False
    return True


def _is_ipv4(text: str) -> bool:
    """Return whether ``text`` is a dotted IPv4 address without leading zeros."""
    octets = text.split(".")
    return len(octets) == 4 and all(
        1 <= len(octet) <= 3
        and all(ch in _DECIMAL_DIGITS for ch in octet)
        and (octet == "0" or octet[0] != "0")
        and int(octet) <= 255
        for octet in octets
    )


def _is_host_name(text: str) -> bool:
    """Return whether ``text`` is a DNS host name, optionally with a final dot.

    Labels hold letters, digits and inner hyphens. A name of only digits and
    dots is not a host name, and a name with several labels needs a last label
    that starts with a letter, as ``java.net.URI`` requires. A single ``0x``
    label with only hex digits after it is not a host name either, since some
    resolvers read it as an IPv4 address.
    """
    if all(ch in _DECIMAL_DIGITS or ch == "." for ch in text):
        return False
    labels = text[:-1].split(".") if text.endswith(".") else text.split(".")
    if (
        len(labels) == 1
        and labels[0][:2] in ("0x", "0X")
        and all(ch in _HEX_DIGITS for ch in labels[0][2:])
    ):
        return False
    if len(labels) > 1 and labels[-1][:1] not in _ALPHA:
        return False
    return all(
        label
        and all(ch in _LABEL_CHARS for ch in label)
        and label[0] != "-"
        and label[-1] != "-"
        for label in labels
    )


def _is_ipv6(text: str) -> bool:
    """Return whether ``text`` is an IPv6 address without a zone id."""
    if "." in text:
        last_colon = text.rfind(":")
        if last_colon < 0 or not _is_ipv4(text[last_colon + 1 :]):
            return False
        # An embedded IPv4 address takes the place of two groups.
        text = text[: last_colon + 1] + "0:0"
    if text.count("::") > 1:
        return False
    if "::" in text:
        head, tail = text.split("::")
        groups = (head.split(":") if head else []) + (tail.split(":") if tail else [])
        if len(groups) > 7:
            return False
    else:
        groups = text.split(":")
        if len(groups) != 8:
            return False
    return all(
        1 <= len(group) <= 4 and all(ch in _HEX_DIGITS for ch in group)
        for group in groups
    )


def _is_port(text: str) -> bool:
    """Return whether ``text`` is ``:`` followed by a port from 1 to 65535."""
    digits = text[1:]
    if (
        text[:1] != ":"
        or not 1 <= len(digits) <= 5
        or not all(ch in _DECIMAL_DIGITS for ch in digits)
    ):
        return False
    port = int(digits)
    return 1 <= port <= 65535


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
        constraint=NumericRange.open_closed(0.0, MAX_TIMEOUT_SECONDS),
        description=(
            "Request timeout in seconds; greater than 0 and at most 86400 (one day)."
        ),
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Parse the connection arguments, rejecting unknown parameters.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        host = arguments.get(self.HOST.get_key())
        if host is not None and not isinstance(host, str):
            msg = f"{self.HOST.get_key()}: expected a string"
            raise ValueError(msg)
        super().__init__(arguments)
        if not self.get(self.HOST):
            msg = f"{self.HOST.get_key()}: expected a non-empty URL"
            raise ValueError(msg)
        if not _is_valid_host_url(self.get(self.HOST)):
            msg = (
                f"{self.HOST.get_key()}: expected a URL such as"
                f" http://localhost:11434, got '{self.get(self.HOST)}'"
            )
            raise ValueError(msg)


@stable(since=V1_0_0)
class OllamaEmbeddingSetupConfiguration(BaseEmbeddingModelSetupConfiguration):
    """Initialization parameters for ``OllamaEmbeddingModelSetup``.

    The ``connection`` option is inherited from
    ``BaseEmbeddingModelSetupConfiguration``; an omitted or ``None`` ``model``
    uses ``nomic-embed-text``. Entries of ``additional_kwargs`` named ``model``,
    ``truncate``, or ``keep_alive`` override the named parameters.
    """

    RESOURCE_NAME: ClassVar[str] = ResourceName.EmbeddingModel.OLLAMA_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        DEFAULT_MODEL,
        description="Ollama embedding model name. Null uses the default.",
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
            "Duration string or seconds to keep the model loaded; null uses the"
            " server default."
        ),
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        {},
        description="Additional Ollama parameters overriding named setup parameters.",
    )

    # Named parameters sent with each request; additional_kwargs entries override them.
    _MODEL_KEYS = ("model", "truncate", "keep_alive")

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate the effective parameters after applying Ollama overrides.

        Raises:
            ValueError: If a parameter is unknown, missing, or has an invalid value.
        """
        super().__init__(self._normalize_model(self._merge_model_parameters(arguments)))
        if not self.get(self.MODEL).strip():
            msg = "Embedding model setup model must not be blank."
            raise ValueError(msg)
        _check_keep_alive(self.get(self.KEEP_ALIVE))
        if any(not isinstance(key, str) for key in self.get(self.ADDITIONAL_KWARGS)):
            msg = "additional_kwargs: expected string keys"
            raise ValueError(msg)

    @classmethod
    def _normalize_model(cls, arguments: Mapping[str, Any]) -> Mapping[str, Any]:
        key = cls.MODEL.get_key()
        if key not in arguments:
            return arguments
        model = arguments[key]
        if model is not None and not isinstance(model, str):
            msg = f"{key}: expected a string"
            raise ValueError(msg)
        if model is not None:
            return arguments
        # Embedding setups treat an explicit None model like an omitted one.
        return {k: v for k, v in arguments.items() if k != key}

    @classmethod
    def _merge_model_parameters(cls, arguments: Mapping[str, Any]) -> Mapping[str, Any]:
        raw = arguments.get("additional_kwargs")
        if not isinstance(raw, Mapping):
            return arguments
        extras = dict(raw)
        merged = dict(arguments)
        for key in cls._MODEL_KEYS:
            if key in extras:
                merged[key] = extras.pop(key)
        merged["additional_kwargs"] = extras
        return merged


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
        Required URL of the Ollama server, for example
        ``http://localhost:11434``. It needs a lowercase ``http://`` or
        ``https://`` scheme; a host name, optionally ending in a dot, of
        dot-separated labels of letters, digits and inner hyphens (no
        underscores; not only digits and dots; not a ``0x`` hexadecimal number;
        with several labels the last one starts with a letter), an IPv4 address,
        or a bracketed IPv6 address without a zone id; an optional port from 1
        to 65535; and an optional path, which may end with one ``/``, without
        empty, ``.`` or ``..`` segments. It must be ASCII and may not contain
        whitespace, ``@``, a query or a fragment; path characters must be URL
        path characters or ``%XX`` escapes.
    timeout : float
        Timeout in seconds for requests to the Ollama server; greater than 0 and
        at most 86400 (default: 60).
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

    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Generate vectors for one text input or an ordered batch.

        The ``model`` keyword argument must be a non-blank string. ``truncate``
        must be a bool. ``keep_alive`` must be a non-blank Ollama duration string
        or a finite number of seconds. An omitted ``truncate`` sends ``True``; an
        explicit ``None`` ``truncate`` and an omitted or ``None`` ``keep_alive`` use
        the server default. Every other keyword argument is sent as an Ollama model
        option. Default models are supplied by the setup.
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

    Parameters are declared in ``OllamaEmbeddingSetupConfiguration``.
    Unknown parameters are rejected.

    Attributes:
    ----------
    connection : str
        Required non-blank name of the referenced connection.
    model : str
        Name of the embedding model to use (default: nomic-embed-text).
    truncate : bool
        Whether Ollama truncates inputs that exceed the model's context length;
        if false, such inputs fail (default: True).
    keep_alive : float | int | str | None
        How long the model stays loaded after a request, as an Ollama duration
        string such as ``"5m"`` or ``"-1m"`` or a finite number of seconds. Blank
        strings are rejected; omitted or ``None`` uses the Ollama server default.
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
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=OllamaEmbeddingSetupConfiguration.ADDITIONAL_KWARGS.get_default_value,
        description=OllamaEmbeddingSetupConfiguration.ADDITIONAL_KWARGS.get_description(),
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

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return the effective named parameters and the additional Ollama options."""
        parameters = self.additional_kwargs.copy()
        for key in OllamaEmbeddingSetupConfiguration._MODEL_KEYS:
            value = getattr(self, key)
            if value is None:
                parameters.pop(key, None)
            else:
                parameters[key] = value
        return parameters
