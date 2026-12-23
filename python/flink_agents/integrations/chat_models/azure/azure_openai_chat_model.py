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
import logging
import re
from typing import Annotated, Any, ClassVar, Dict, List, Mapping, NoReturn, Sequence

from openai import NOT_GIVEN, AzureOpenAI

# Private SDK module (leading underscore): the openai client itself uses this helper to
# build the strict json_schema for response_format, and there is no public re-export. It
# has existed at this path since the structured-output support in openai 1.66.3 (the
# pinned minimum). A future openai bump that moves it will fail loudly on import here.
from openai.lib._pydantic import to_strict_json_schema
from pydantic import Field, PrivateAttr, ValidationError, model_validator
from typing_extensions import override

from flink_agents.api.agents.types import (
    OutputSchema,
    contains_open_object,
    native_output_model,
    render_output_schema,
)
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
    NativeStructuredOutputSupport,
)
from flink_agents.api.chat_result import ChatResult, TokenUsage
from flink_agents.api.configuration import NonBlank, NumericRange
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental, experimental, stable
from flink_agents.api.tools.tool import Tool
from flink_agents.integrations.chat_models.chat_model_utils import to_openai_tool
from flink_agents.integrations.chat_models.openai.openai_chat_model import (
    MAX_OPENAI_RETRIES,
    MAX_OPENAI_TIMEOUT_SECONDS,
    OpenAICompatibleConnectionConfiguration,
    OpenAICompatibleSetupConfiguration,
)
from flink_agents.integrations.chat_models.openai.openai_utils import (
    convert_from_openai_message,
    convert_to_openai_messages,
)

logger = logging.getLogger(__name__)

# Models that both have documented json_schema strict Structured Outputs support and are
# served on the Chat Completions API, which is the API this connection calls. The set is
# that intersection, taken from two sources:
# https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/structured-outputs
# lists the models supporting Structured Outputs on any API, and
# https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/reasoning carries the
# per-model feature table whose "Chat Completions API" row excludes the models Azure
# serves only on the Responses API.
#
# Matching is exact, never by prefix: Azure exposes a deployment's model name and model
# version as separate properties, so a name carries no version to discriminate on. The
# documented list includes gpt-4o only at versions 2024-08-06 and 2024-11-20 while
# version 2024-05-13 is unsupported, so a bare "gpt-4o" is ambiguous and is deliberately
# absent from the set below. An unrecognized name reports not-capable, which the
# structured-output query reports as FEASIBLE rather than NATIVE_RECOMMENDED.
_NATIVE_STRUCTURED_OUTPUT_MODELS = frozenset(
    {
        "gpt-5.1",
        "gpt-5.1-chat",
        "gpt-5",
        "gpt-5-mini",
        "gpt-5-nano",
        "o3-mini",
        "o1",
        "gpt-4o-mini",
        "gpt-4.1",
        "gpt-4.1-nano",
        "gpt-4.1-mini",
        "o4-mini",
        "o3",
    }
)

# Date prefix of 2024-08-01-preview, the earliest api-version Azure documents as
# supporting structured outputs.
_MIN_STRUCTURED_OUTPUT_API_VERSION = "2024-08-01"

# Leading zero-padded YYYY-MM-DD date of the api-version form Azure documents, which
# is a date optionally carrying a suffix such as -preview. The ASCII flag restricts \d
# to 0-9, so a value written with other Unicode decimal digits is not read as a date.
_API_VERSION_DATE_PREFIX = re.compile(r"^\d{4}-\d{2}-\d{2}", re.ASCII)


def _native_response_format(output_schema: Any) -> Dict[str, Any] | None:
    """Build the ``response_format`` for a native structured-output request.

    Returns ``None`` (leaving behavior unchanged) unless the schema is a ``BaseModel``
    subclass. A ``RowTypeInfo`` schema is skipped so it keeps the prompt-engineering
    fallback.

    Raises ``TypeError`` if a ``BaseModel`` schema cannot be rendered, naming the
    schema class rather than letting the renderer's own error, which names only its
    internals, surface from a request the provider never sees. A schema that renders
    but declares no fields is sent as it is, leaving the provider to accept or refuse
    the document it receives.
    """
    model = native_output_model(output_schema)
    if model is None:
        return None
    return {
        "type": "json_schema",
        "json_schema": {
            "name": model.__name__,
            "schema": render_output_schema(model, to_strict_json_schema),
            "strict": True,
        },
    }


def _validate_http_map(key: str, values: dict | None) -> None:
    """Keep Azure authentication and the API version under connection control."""
    if values is None:
        return

    def invalid(reason: str) -> NoReturn:
        # A plain ValueError here would include the connection's API key in JSON.
        title = "Azure OpenAI"
        raise ValidationError.from_exception_data(
            title,
            [{"type": "value_error", "loc": (key,), "ctx": {"error": reason}}],
            hide_input=True,
        )

    seen: set[str] = set()
    for name, value in values.items():
        if not isinstance(name, str) or not isinstance(value, str):
            invalid("expected string names and values")
        lower = name.lower()
        if key.endswith("query"):
            if lower == "api-version":
                invalid("api-version is set by the Azure connection")
            continue
        if lower == "api-key":
            invalid("api-key is set by the Azure connection")
        if lower in seen:
            invalid("duplicate HTTP header name")
        seen.add(lower)
        if not re.fullmatch(r"[a-zA-Z0-9!#$%&'*+\-.^_`|~]+", name):
            invalid("invalid HTTP header name")
        # Transport errors can include the entire header value.
        if value != value.strip() or not re.fullmatch(r"[\t\x20-\x7e]*", value):
            invalid("invalid HTTP header value")


@stable(since=V1_0_0)
class AzureOpenAIConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for an Azure OpenAI connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.AZURE_OPENAI_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key",
        str,
        required=True,
        constraint=NonBlank(),
        description="Azure OpenAI API key.",
    )
    API_VERSION: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_version",
        str,
        required=True,
        constraint=NonBlank(),
        description="Azure OpenAI REST API version.",
    )
    AZURE_ENDPOINT: ClassVar[ResourceOption[str]] = ResourceOption(
        "azure_endpoint",
        str,
        required=True,
        constraint=NonBlank(),
        description="Azure OpenAI resource or gateway URL.",
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = (
        OpenAICompatibleConnectionConfiguration.TIMEOUT
    )
    MAX_RETRIES: ClassVar[ResourceOption[int]] = (
        OpenAICompatibleConnectionConfiguration.MAX_RETRIES
    )

    DEFAULT_HEADERS: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        OpenAICompatibleConnectionConfiguration.DEFAULT_HEADERS
    )
    DEFAULT_QUERY: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "default_query", dict, description="URL query parameters for every request."
        )
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Keep credentials out of serialized validation errors."""
        try:
            super().__init__(arguments)
        except ValidationError as exc:
            # A missing field can include the entire input, including the API key.
            raise ValidationError.from_exception_data(
                exc.title,
                exc.errors(include_input=False, include_url=False),
                hide_input=True,
            ) from None
        _validate_http_map("default_headers", self.get(self.DEFAULT_HEADERS))
        _validate_http_map("default_query", self.get(self.DEFAULT_QUERY))


@stable(since=V1_0_0)
class AzureOpenAISetupConfiguration(BaseChatModelSetupConfiguration):
    """Model parameters for an Azure OpenAI deployment."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.AZURE_OPENAI_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        required=True,
        constraint=NonBlank(),
        description="Azure deployment name.",
    )
    MODEL_OF_AZURE_DEPLOYMENT: ClassVar[ResourceOption[str]] = ResourceOption(
        "model_of_azure_deployment",
        str,
        constraint=NonBlank(),
        description="Backing model name for token metrics and native structured output detection.",
    )
    TEMPERATURE: ClassVar[ResourceOption[float]] = (
        OpenAICompatibleSetupConfiguration.TEMPERATURE
    )
    MAX_COMPLETION_TOKENS: ClassVar[ResourceOption[int]] = (
        OpenAICompatibleSetupConfiguration.MAX_COMPLETION_TOKENS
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
            constraint=NumericRange.closed(0.0, MAX_OPENAI_TIMEOUT_SECONDS),
            description="Override the connection timeout in seconds. Zero disables timeouts.",
        )
    )

    OPTIONS = (
        "model",
        "model_of_azure_deployment",
        "temperature",
        "max_completion_tokens",
        EXTRA_HEADERS.get_key(),
        EXTRA_QUERY.get_key(),
        TIMEOUT.get_key(),
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate HTTP options after applying additional_kwargs."""
        super().__init__(arguments)
        _validate_http_map("extra_headers", self.get(self.EXTRA_HEADERS))
        _validate_http_map("extra_query", self.get(self.EXTRA_QUERY))

    @classmethod
    @override
    @experimental(since=V1_0_0)
    def parse_parameters(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Validate the HTTP options supplied for this call."""
        overrides = super().parse_parameters(arguments)
        _validate_http_map("extra_headers", overrides.get("extra_headers"))
        _validate_http_map("extra_query", overrides.get("extra_query"))
        return overrides


class AzureOpenAIChatModelConnection(BaseChatModelConnection):
    """Connect to an Azure OpenAI endpoint using its API key and REST API version."""

    api_key: str = Field(
        repr=False,
        description=AzureOpenAIConnectionConfiguration.API_KEY.get_description(),
    )
    api_version: str = Field(
        description=AzureOpenAIConnectionConfiguration.API_VERSION.get_description(),
    )
    azure_endpoint: str = Field(
        description=AzureOpenAIConnectionConfiguration.AZURE_ENDPOINT.get_description(),
    )
    timeout: float = Field(
        default=AzureOpenAIConnectionConfiguration.TIMEOUT.get_default_value(),
        description=AzureOpenAIConnectionConfiguration.TIMEOUT.get_description(),
        ge=0,
        le=MAX_OPENAI_TIMEOUT_SECONDS,
        allow_inf_nan=False,
    )
    max_retries: int = Field(
        default=AzureOpenAIConnectionConfiguration.MAX_RETRIES.get_default_value(),
        description=AzureOpenAIConnectionConfiguration.MAX_RETRIES.get_description(),
        ge=0,
        le=MAX_OPENAI_RETRIES,
    )

    default_headers: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=AzureOpenAIConnectionConfiguration.DEFAULT_HEADERS.get_description(),
    )
    default_query: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=AzureOpenAIConnectionConfiguration.DEFAULT_QUERY.get_description(),
    )

    @model_validator(mode="before")
    @classmethod
    def _parse_connection_options(cls, values: Any) -> Any:
        return AzureOpenAIConnectionConfiguration._parse_resource_arguments(values)

    _client: AzureOpenAI | None = PrivateAttr(default=None)

    @property
    def client(self) -> AzureOpenAI:
        """Get Azure OpenAI client."""
        if self._client is None:
            self._client = AzureOpenAI(
                azure_endpoint=self.azure_endpoint,
                api_key=self.api_key,
                api_version=self.api_version,
                # Match Java's Duration.ZERO: None avoids an immediate timeout in httpx.
                timeout=None if self.timeout == 0 else self.timeout,
                max_retries=self.max_retries,
                default_headers=self.default_headers,
                default_query=self.default_query,
            )
        return self._client

    @override
    def supports_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> NativeStructuredOutputSupport:
        """``INFEASIBLE`` exactly when ``chat`` skips its native branch.

        Feasibility is the helper the native branch asks; capability only separates
        ``FEASIBLE`` from ``NATIVE_RECOMMENDED``, judged on the model backing the
        deployment, never the deployment name the request targets.
        """
        if not self._can_apply_native_structured_output(
            output_schema, tools, model_kwargs
        ):
            return NativeStructuredOutputSupport.INFEASIBLE
        if self._model_supports_native_structured_output(
            self._effective_model_for(model_kwargs)
        ):
            return NativeStructuredOutputSupport.NATIVE_RECOMMENDED
        return NativeStructuredOutputSupport.FEASIBLE

    def _model_supports_native_structured_output(
        self, effective_model: str | None
    ) -> bool:
        """Whether Azure documents json_schema strict support for ``effective_model``.

        ``effective_model`` is the model backing an Azure deployment, not the deployment
        name. See the module-level allowlist for the source of truth and for why the
        match is exact. An unrecognized model reports ``False``. The answer shapes only
        the structured-output query; the request carries a schema it is handed whatever
        this reports.
        """
        if not effective_model:
            return False
        return effective_model in _NATIVE_STRUCTURED_OUTPUT_MODELS

    def _effective_model_for(
        self, model_kwargs: Mapping[str, Any] | None
    ) -> str | None:
        """The model backing the deployment, read from ``model_of_azure_deployment``.

        The ``model`` parameter carries the deployment name the request is issued
        against. That name is chosen by the user, and although it commonly echoes the
        model behind it, nothing keeps the two in step once the deployment is
        repointed, so it is never the answer here. Leaving the backing model unset
        reports even a capable deployment ``FEASIBLE`` rather than classifying a
        deployment name on its spelling.
        """
        if model_kwargs is None:
            return None
        return model_kwargs.get("model_of_azure_deployment")

    def _api_version_supports_structured_output(self) -> bool:
        """Whether the configured api-version reaches the structured-output floor.

        Azure documents ``2024-08-01-preview`` as the first api-version supporting
        structured outputs, and whether an older version rejects ``response_format`` or
        silently ignores it is not documented. The request therefore never carries
        ``response_format`` below the floor, which is safe under either behavior.

        Only the documented api-version form is classified, a zero-padded
        ``YYYY-MM-DD`` date optionally suffixed ``-preview``; over that form comparing
        the leading date lexicographically is exact. A value of any other shape,
        including the GA ``v1`` literal, reports ``False`` and keeps the prompt
        fallback. That is the accurate answer for ``v1``: ``AzureOpenAI`` reaches the
        service through the deployment-scoped path
        ``/openai/deployments/{deployment}/chat/completions`` with the api-version
        carried as a query parameter, so the ``v1`` literal is sent as
        ``?api-version=v1`` rather than selecting Azure's ``/openai/v1`` endpoint.
        """
        if not _API_VERSION_DATE_PREFIX.match(self.api_version):
            return False
        return self.api_version[:10] >= _MIN_STRUCTURED_OUTPUT_API_VERSION

    def _can_apply_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> bool:
        """Whether a request built from these inputs would carry a native
        ``response_format``, leaving the effective model's capability out of the answer.

        Two conditions. Only a ``BaseModel`` subclass has a native translation here,
        and only one whose schema admits no undeclared keys: a ``dict`` field admits
        them, and strict mode requires every object to be closed. A ``RowTypeInfo``
        wrapped in ``OutputSchema``, or no schema at all, has none. And the configured
        api-version has to reach the structured-output floor, which is a property of
        this connection rather than of the request.

        A caller-supplied ``response_format`` is deliberately not a condition: the
        branch sets the format and then raises on that conflict rather than skipping,
        so a caller that asked here first can still be met with an exception.
        Reporting the conflict infeasible instead would turn a documented error into a
        silently unconstrained request. Rendering raises likewise, on a ``BaseModel``
        that carries no JSON Schema, so a ``True`` is not a promise the call succeeds.

        Neither the tools nor the parameters are read: this connection sends a native
        schema alongside bound tools, and the parameter that would bear on the answer
        is the model backing the deployment, which is the capability question this
        excludes.

        Parameters
        ----------
        output_schema : OutputSchema | None
            The schema the request would carry, or ``None`` for an unconstrained
            request.
        tools : List[Tool] | None
            Not read; bound tools do not stop this connection sending a native schema.
        model_kwargs : Mapping[str, Any] | None
            Not read.

        Returns:
        -------
        bool
            ``True`` if ``output_schema`` wraps a ``BaseModel`` subclass whose schema
            admits no undeclared keys, and the configured api-version reaches the
            structured-output floor.
        """
        model = native_output_model(output_schema)
        return (
            model is not None
            and self._api_version_supports_structured_output()
            and not contains_open_object(model)
        )

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Direct communication with model service for chat conversation.

        Parameters
        ----------
        messages : Sequence[ChatMessage]
            Input message sequence
        tools : Optional[List]
            List of tools that can be called by the model
        output_schema : OutputSchema | None
            The schema the response should conform to, or ``None`` for an unconstrained
            response. Native structured output is applied for a ``BaseModel`` schema
            with an api-version that supports it, whatever model backs the deployment;
            a ``RowTypeInfo`` schema or an older api-version keeps the
            prompt-engineering fallback. Where native output applies, a caller-supplied
            non-null ``response_format`` conflicts with it and raises ``ValueError``.
        **kwargs : Any
            Flat, provider-ready parameters including the deployment as ``model``.
            Undeclared parameters are sent as fields of the JSON request body.
            Use ``AzureOpenAIChatModelSetup.chat()`` for conversion and validation.

        Returns:
        -------
        ChatResult
            Model response message. When the response carries a finish reason,
            it is available as ``ChatResult.finish_reason``.
        """
        if "additional_kwargs" in kwargs:
            msg = "additional_kwargs is only allowed during setup initialization."
            raise ValueError(msg)
        # Ask about the same flat parameters the setup supplied, before removing
        # the deployment and its backing model from the SDK arguments.
        use_native = self._can_apply_native_structured_output(
            output_schema, tools, kwargs.copy()
        )
        azure_deployment = kwargs.pop("model", None)
        if not isinstance(azure_deployment, str) or not azure_deployment.strip():
            msg = "model must be a non-blank Azure deployment name."
            raise ValueError(msg)
        model_of_azure_deployment = kwargs.pop("model_of_azure_deployment", None)

        tool_specs = None
        if tools is not None:
            tool_specs = [to_openai_tool(metadata=tool.metadata) for tool in tools]

        # Only declared options belong in SDK arguments. Pass all remaining
        # parameters through as literal JSON fields, including "extra_body".
        request = AzureOpenAISetupConfiguration.parse_parameters(
            {
                key: kwargs.pop(key)
                for key in AzureOpenAISetupConfiguration.OPTIONS
                if key in kwargs
            }
        )
        # Omit cleared HTTP options to inherit the connection defaults.
        for key in ("extra_headers", "extra_query", "timeout"):
            if request.get(key) is None:
                request.pop(key, None)
        if request.get("timeout") == 0:
            request["timeout"] = None  # The SDK disables timeouts with None.
        if use_native:
            if kwargs.pop("response_format", None) is not None:
                native_model = native_output_model(output_schema)
                msg = (
                    f"The {native_model.__name__} output schema "
                    "is sent as response_format, so response_format must not also be passed. "
                    "Remove that value or omit output_schema to set response_format directly."
                )
                raise ValueError(msg)
            request["response_format"] = _native_response_format(output_schema)

        response = self.client.chat.completions.create(
            # Azure OpenAI APIs use Azure deployment name as the model parameter
            model=azure_deployment,
            messages=convert_to_openai_messages(messages),
            tools=tool_specs or NOT_GIVEN,
            extra_body=kwargs or None,
            **request,
        )

        choice = response.choices[0]
        return ChatResult(
            message=convert_from_openai_message(choice.message),
            model=model_of_azure_deployment,
            response_id=response.id,
            usage=TokenUsage(
                prompt_tokens=response.usage.prompt_tokens,
                completion_tokens=response.usage.completion_tokens,
            )
            if response.usage
            else None,
            finish_reason=choice.finish_reason,
        )


class AzureOpenAIChatModelSetup(BaseChatModelSetup):
    """Configure a deployment and optional model parameters for Azure OpenAI.

    ``model`` selects the deployment. ``model_of_azure_deployment`` identifies the
    backing model for token metrics and native structured output detection.
    For older deployments that require ``max_tokens``, pass it in
    ``additional_kwargs`` and leave ``max_completion_tokens`` unset.
    """

    _setup_configuration: ClassVar[type[AzureOpenAISetupConfiguration]] = (
        AzureOpenAISetupConfiguration
    )
    model: str = Field(
        description=AzureOpenAISetupConfiguration.MODEL.get_description()
    )
    model_of_azure_deployment: str | None = Field(
        default=None,
        description=AzureOpenAISetupConfiguration.MODEL_OF_AZURE_DEPLOYMENT.get_description(),
    )
    temperature: float | None = Field(
        default=None,
        description=AzureOpenAISetupConfiguration.TEMPERATURE.get_description(),
    )
    max_completion_tokens: int | None = Field(
        default=None,
        description=AzureOpenAISetupConfiguration.MAX_COMPLETION_TOKENS.get_description(),
    )

    extra_headers: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=AzureOpenAISetupConfiguration.EXTRA_HEADERS.get_description(),
    )
    extra_query: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=AzureOpenAISetupConfiguration.EXTRA_QUERY.get_description(),
    )
    timeout: float | None = Field(
        default=None,
        description=AzureOpenAISetupConfiguration.TIMEOUT.get_description(),
    )

    @override
    def model_post_init(self, context: Any) -> None:
        """Warn when token metrics have no backing model to attribute usage to."""
        if self.model_of_azure_deployment is None:
            logger.warning(
                "Set model_of_azure_deployment to record Azure OpenAI token usage metrics."
            )
