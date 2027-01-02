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
from typing import (
    Annotated,
    Any,
    ClassVar,
    Dict,
    List,
    Literal,
    Mapping,
    Sequence,
    get_args,
)

import httpx
import httpx2
from openai import NOT_GIVEN, OpenAI

# Private SDK module (leading underscore): the openai client itself uses this helper to
# build the strict json_schema for response_format, and there is no public re-export. It
# has existed at this path since the structured-output support in openai 1.66.3.
# A future openai bump that moves it will fail loudly on import here.
from openai.lib._pydantic import to_strict_json_schema
from pydantic import Field, PrivateAttr
from typing_extensions import override

from flink_agentic_streams.api.agents.types import (
    OutputSchema,
    contains_open_object,
    native_output_model,
    render_output_schema,
)
from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_models.chat_model import (
    _EMPTY_PROMPT_ARGS,
    BaseChatModelConnection,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
    NativeStructuredOutputSupport,
)
from flink_agentic_streams.api.chat_result import ChatResult, TokenUsage
from flink_agentic_streams.api.configuration import (
    AllowedValues,
    NonBlank,
    NumericRange,
)
from flink_agentic_streams.api.resource import ResourceName
from flink_agentic_streams.api.resource_configuration import ResourceConfiguration
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import Experimental, experimental, stable
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.integrations.chat_models.chat_model_utils import (
    to_openai_tool,
)
from flink_agentic_streams.integrations.chat_models.openai.openai_utils import (
    convert_from_openai_message,
    convert_to_openai_messages,
    requested_audio_format,
    resolve_openai_credentials,
)

DEFAULT_OPENAI_MODEL = "gpt-6-luna"
MAX_OPENAI_TIMEOUT_SECONDS = 2_147_483.647
MAX_OPENAI_RETRIES = 2_147_483_647

# Models with documented json_schema strict Structured Outputs support. Source of
# truth: https://platform.openai.com/docs/guides/structured-outputs
#
# A name carrying a non-text modality marker is rejected before anything else. Audio,
# realtime, speech and transcription variants expose no json_schema response format
# even though they share the name prefix of a capable text family, so the marker check
# has to win over a prefix match rather than merely coexist with it.
#
# A text family whose entire lifetime post-dates the Structured Outputs cutoff is
# matched by name prefix, so its dated snapshots and size variants resolve without
# enumerating each one.
#
# Two cases cannot use a prefix and are matched exactly instead. The gpt-4o family
# straddles the cutoff -- gpt-4o-2024-05-13 predates it and is not capable -- so the
# boundary there is temporal rather than nominal. The o1 family is not uniform: o1 is
# capable while o1-mini is not, so an "o1" prefix would admit an incapable sibling.
#
# A name outside every listed family reports not-capable, which the structured-output
# query reports as FEASIBLE rather than NATIVE_RECOMMENDED. Within a listed family the
# prefix assumes capability, so a family variant that ships without json_schema support
# has to be excluded explicitly, either by a marker that appears in no capable name or
# by replacing the family prefix with exact names.
_NON_TEXT_MODALITY_MARKERS = ("-audio", "-realtime", "-tts", "-transcribe")
_NATIVE_STRUCTURED_OUTPUT_FAMILY_PREFIXES = (
    "gpt-4o-mini",
    "gpt-4o-search-preview",
    "gpt-4.1",
    "gpt-5",
    "gpt-6",
    "o3",
    "o4-mini",
)
_NATIVE_STRUCTURED_OUTPUT_MODELS = frozenset(
    {"gpt-4o", "gpt-4o-2024-08-06", "gpt-4o-2024-11-20", "o1", "o1-2024-12-17"}
)

# Models whose OpenAI model page states: "Chat Completions supports function calling
# only with `reasoning_effort` set to `none`." Source of truth:
# https://developers.openai.com/api/docs/models/gpt-6-luna and
# https://developers.openai.com/api/docs/models/gpt-6-sol
#
# Matched exactly rather than by a "gpt-6" prefix: other GPT-6 models reject "none"
# (for example gpt-6.2-astra) or call tools through the Responses API only, so "none"
# would either fail the request or turn reasoning off without making tool calls
# possible.
_MODELS_CALLING_TOOLS_ONLY_WITHOUT_REASONING = ("gpt-6-luna", "gpt-6-sol")

_ReasoningEffort = Literal["none", "minimal", "low", "medium", "high", "xhigh", "max"]


def _native_response_format(output_schema: Any) -> Dict[str, Any] | None:
    """Build the OpenAI ``response_format`` for a native structured-output request.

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


def _validate_string_map(key: str, values: dict | None) -> None:
    """Require string names and values for HTTP headers and query parameters."""
    if values is not None and any(
        not isinstance(k, str) or not isinstance(v, str) for k, v in values.items()
    ):
        msg = f"{key}: expected string names and values"
        raise ValueError(msg)


@stable(since=V1_0_0)
class OpenAICompatibleConnectionConfiguration(ResourceConfiguration):
    """Transport options shared by OpenAI and compatible chat clients."""

    MAX_RETRIES: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_retries",
        int,
        3,
        constraint=NumericRange.closed(0, MAX_OPENAI_RETRIES),
        description="Maximum SDK retries after the first attempt. Zero disables retries.",
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "timeout",
        float,
        60.0,
        constraint=NumericRange.closed(0.0, MAX_OPENAI_TIMEOUT_SECONDS),
        description="Request timeout in seconds. Zero disables timeouts.",
    )
    DEFAULT_HEADERS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "default_headers", dict, description="Extra HTTP headers for every request."
    )
    DEFAULT_QUERY: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "default_query", dict, description="URL query parameters for every request."
        )
    )
    REUSE_CLIENT: Annotated[ResourceOption[bool], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "reuse_client", bool, True, description="Reuse the client between requests."
        )
    )
    HTTP_CLIENT: Annotated[ResourceOption[object], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "http_client", object, description="Custom synchronous HTTP client."
        )
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate HTTP options and the optional custom transport."""
        super().__init__(arguments)
        _validate_string_map("default_headers", self.get(self.DEFAULT_HEADERS))
        _validate_string_map("default_query", self.get(self.DEFAULT_QUERY))
        client = self.get(self.HTTP_CLIENT)
        if client is not None and not isinstance(client, httpx.Client | httpx2.Client):
            msg = "http_client: expected an httpx.Client or httpx2.Client"
            raise TypeError(msg)


@stable(since=V1_0_0)
class OpenAIConnectionConfiguration(OpenAICompatibleConnectionConfiguration):
    """Initialization parameters for the OpenAI Chat Completions client."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key",
        str,
        required=True,
        constraint=NonBlank(),
        description="OpenAI API key, also read from OPENAI_API_KEY or the SDK.",
    )
    API_BASE_URL: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_base_url",
        str,
        constraint=NonBlank(),
        description="OpenAI endpoint, also read from OPENAI_API_BASE_URL or the SDK.",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Resolve credentials before checking the required API key."""
        api_key, api_base_url = resolve_openai_credentials(
            api_key=arguments.get("api_key"), api_base_url=arguments.get("api_base_url")
        )
        super().__init__(
            {**arguments, "api_key": api_key, "api_base_url": api_base_url}
        )


class OpenAIChatModelConnection(BaseChatModelConnection):
    """The connection to the OpenAI LLM.

    Attributes:
    ----------
    api_key : str
        The OpenAI API key.
    api_base_url : str
        The base URL for OpenAI API.
    max_retries : int
        The maximum number of API retries.
    timeout : float
        How long to wait, in seconds, for an API call before failing.
    default_headers : Optional[Dict[str, str]]
        The default headers for API requests.
    default_query : Optional[Dict[str, str]]
        URL query parameters for every request. ``extra_query`` overrides matching keys.
    reuse_client : bool
        Whether to reuse the OpenAI client between requests.
    http_client : httpx.Client | httpx2.Client | None
        Optional synchronous transport for direct Python construction.
    """

    _configuration: ClassVar[type[OpenAICompatibleConnectionConfiguration]] = (
        OpenAIConnectionConfiguration
    )
    api_key: str = Field(
        repr=False, description=OpenAIConnectionConfiguration.API_KEY.get_description()
    )
    api_base_url: str = Field(
        description=OpenAIConnectionConfiguration.API_BASE_URL.get_description()
    )
    max_retries: int = Field(
        default=OpenAIConnectionConfiguration.MAX_RETRIES.get_default_value(),
        description=OpenAIConnectionConfiguration.MAX_RETRIES.get_description(),
    )
    timeout: float = Field(
        default=OpenAIConnectionConfiguration.TIMEOUT.get_default_value(),
        description=OpenAIConnectionConfiguration.TIMEOUT.get_description(),
    )
    default_headers: Dict[str, str] | None = Field(
        default=None,
        description=OpenAIConnectionConfiguration.DEFAULT_HEADERS.get_description(),
    )
    default_query: Dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=OpenAIConnectionConfiguration.DEFAULT_QUERY.get_description(),
    )
    reuse_client: bool = Field(
        default=OpenAIConnectionConfiguration.REUSE_CLIENT.get_default_value(),
        description=OpenAIConnectionConfiguration.REUSE_CLIENT.get_description(),
    )

    _client: OpenAI | None = PrivateAttr(default=None)
    _http_client: httpx.Client | httpx2.Client | None = PrivateAttr()

    def __init__(
        self,
        *,
        api_key: str | None = None,
        api_base_url: str | None = None,
        max_retries: int = OpenAIConnectionConfiguration.MAX_RETRIES.get_default_value(),
        timeout: float = OpenAIConnectionConfiguration.TIMEOUT.get_default_value(),
        reuse_client: bool = (
            OpenAIConnectionConfiguration.REUSE_CLIENT.get_default_value()
        ),
        http_client: httpx.Client | httpx2.Client | None = None,
        **kwargs: Any,
    ) -> None:
        """Parse client options and keep the transport out of serialized fields."""
        options = self._configuration._parse_resource_arguments(
            {
                **kwargs,
                "api_key": api_key,
                "api_base_url": api_base_url,
                "max_retries": max_retries,
                "timeout": timeout,
                "reuse_client": reuse_client,
                "http_client": http_client,
            }
        )
        client = options.pop("http_client")
        super().__init__(**options)
        self._http_client = client
        if self.timeout == 0 and self._http_client is not None:
            self._http_client.timeout = None

    @property
    def client(self) -> OpenAI:
        """Get OpenAI client."""
        config = self.__get_client_kwargs()

        if not self.reuse_client:
            return OpenAI(**config)

        if self._client is None:
            self._client = OpenAI(**config)
        return self._client

    def __get_client_kwargs(self) -> Dict[str, Any]:
        return {
            "api_key": self.api_key,
            "base_url": self.api_base_url,
            "max_retries": self.max_retries,
            "timeout": None if self.timeout == 0 else self.timeout,
            "default_headers": self.default_headers,
            "default_query": self.default_query,
            "http_client": self._http_client,
        }

    @override
    def supports_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> NativeStructuredOutputSupport:
        """``INFEASIBLE`` exactly when ``chat`` skips its native branch.

        Feasibility is the helper the native branch asks; capability, judged on the
        ``model`` parameter verbatim, only separates ``FEASIBLE`` from
        ``NATIVE_RECOMMENDED``.
        """
        if not self._can_apply_native_structured_output(
            output_schema, tools, model_kwargs
        ):
            return NativeStructuredOutputSupport.INFEASIBLE
        effective_model = None if model_kwargs is None else model_kwargs.get("model")
        if self._model_supports_native_structured_output(effective_model):
            return NativeStructuredOutputSupport.NATIVE_RECOMMENDED
        return NativeStructuredOutputSupport.FEASIBLE

    def _model_supports_native_structured_output(
        self, effective_model: str | None
    ) -> bool:
        """Whether OpenAI documents json_schema strict support for ``effective_model``.

        See the module-level allowlist for the source of truth and the rationale for
        rejecting non-text modality variants, matching capable text families by prefix,
        and matching the gpt-4o snapshots and the o1 names exactly. A name outside
        every listed family reports ``False``. The answer shapes only the
        structured-output query; the request carries a schema it is handed whatever
        this reports.
        """
        if not effective_model:
            return False
        if any(marker in effective_model for marker in _NON_TEXT_MODALITY_MARKERS):
            return False
        return (
            effective_model.startswith(_NATIVE_STRUCTURED_OUTPUT_FAMILY_PREFIXES)
            or effective_model in _NATIVE_STRUCTURED_OUTPUT_MODELS
        )

    def _can_apply_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> bool:
        """Whether a request built from these inputs would carry a native
        ``response_format``, leaving the effective model's capability out of the answer.

        Only a ``BaseModel`` subclass has a native translation here; a ``RowTypeInfo``
        wrapped in ``OutputSchema``, or no schema at all, has none and keeps the
        prompt-engineering fallback. So does a model whose schema admits undeclared
        keys, such as one with a ``dict`` field, since strict mode requires every
        object to be closed. Nothing else about the request constrains the native
        branch, so neither the tools nor the parameters are read: this connection
        sends a native schema alongside bound tools, and the one parameter that would
        bear on the answer is the model, which is the capability question this excludes.

        A ``True`` is not a promise that the call succeeds. The branch renders the
        schema once it has decided to apply it, and rendering raises on a ``BaseModel``
        that carries no JSON Schema.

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
            admits no undeclared keys.
        """
        model = native_output_model(output_schema)
        return model is not None and not contains_open_object(model)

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
            whatever the model; a ``RowTypeInfo`` schema keeps the prompt-engineering
            fallback.
        **kwargs : Any
            Additional parameters passed to the model service (e.g., temperature,
            max_completion_tokens, etc.)

        Returns:
        -------
        ChatResult
            Model response message. When the response carries a finish reason,
            it is available as ``ChatResult.finish_reason``.
        """
        native = self._can_apply_native_structured_output(output_schema, tools, kwargs)

        # A framework parameter for the tool definitions, not a request field.
        strict = kwargs.pop("strict", False)
        if not tools:
            kwargs.pop("parallel_tool_calls", None)
        tool_specs = None
        if tools is not None:
            tool_specs = [to_openai_tool(metadata=tool.metadata) for tool in tools]
            for tool_spec in tool_specs:
                if tool_spec["type"] == "function":
                    tool_spec["function"]["strict"] = strict
                    tool_spec["function"]["parameters"]["additionalProperties"] = False

        # Only declared options are SDK arguments. Compatible servers can accept
        # additional JSON fields that the SDK does not recognize.
        request = {
            key: kwargs.pop(key)
            for option in OpenAISetupConfiguration.OPTIONS
            if (key := option.get_key()) in kwargs
        }
        # Omit cleared HTTP options to inherit the connection defaults.
        for key in ("extra_headers", "extra_query", "timeout"):
            if request.get(key) is None:
                request.pop(key, None)
        if request.get("timeout") == 0:
            request["timeout"] = None  # The SDK disables timeouts with None.
        if native:
            kwargs.pop("response_format", None)
            request["response_format"] = _native_response_format(output_schema)

        openai_messages = convert_to_openai_messages(messages)
        client = self.client
        try:
            response = client.chat.completions.create(
                messages=openai_messages,
                tools=tool_specs or NOT_GIVEN,
                extra_body=kwargs or None,
                **request,
            )
        finally:
            # Close per-call SDK-owned clients without closing a caller-supplied
            # http_client, because OpenAI.close() closes the underlying transport.
            if not self.reuse_client and self._http_client is None:
                client.close()

        choice = response.choices[0]
        return ChatResult(
            message=convert_from_openai_message(
                choice.message, requested_audio_format(kwargs)
            ),
            model=request.get("model"),
            response_id=response.id,
            usage=TokenUsage(
                prompt_tokens=response.usage.prompt_tokens,
                completion_tokens=response.usage.completion_tokens,
            )
            if response.usage
            else None,
            finish_reason=choice.finish_reason,
        )

    @override
    def close(self) -> None:
        if self._client is not None:
            try:
                self._client.close()
            finally:
                self._client = None


@stable(since=V1_0_0)
class OpenAICompatibleSetupConfiguration(BaseChatModelSetupConfiguration):
    """Request parameters shared by OpenAI and compatible chat clients."""

    TEMPERATURE: ClassVar[ResourceOption[float]] = ResourceOption(
        "temperature",
        float,
        constraint=NumericRange.closed(0.0, 2.0),
        description="Sampling temperature. Omit to use the model default.",
    )
    MAX_COMPLETION_TOKENS: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_completion_tokens",
        int,
        constraint=NumericRange.closed(1, 2_147_483_647),
        description="Maximum number of generated tokens, including reasoning tokens.",
    )
    PARALLEL_TOOL_CALLS: Annotated[ResourceOption[bool], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "parallel_tool_calls",
            bool,
            description="Allow the model to request multiple tool calls in one turn.",
        )
    )
    STRICT: ClassVar[ResourceOption[bool]] = ResourceOption(
        "strict", bool, False, description="Enable strict schemas for function tools."
    )
    REASONING_EFFORT: Annotated[ResourceOption[str], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "reasoning_effort",
            str,
            constraint=AllowedValues(get_args(_ReasoningEffort)),
            description="Reasoning effort for models that support it.",
        )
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
        TEMPERATURE,
        MAX_COMPLETION_TOKENS,
        PARALLEL_TOOL_CALLS,
        STRICT,
        REASONING_EFFORT,
        EXTRA_HEADERS,
        EXTRA_QUERY,
        TIMEOUT,
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate HTTP options after applying additional_kwargs."""
        super().__init__(arguments)
        _validate_string_map("extra_headers", self.get(self.EXTRA_HEADERS))
        _validate_string_map("extra_query", self.get(self.EXTRA_QUERY))

    @classmethod
    @override
    @experimental(since=V1_0_0)
    def parse_parameters(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Validate the HTTP options supplied for this call."""
        overrides = super().parse_parameters(arguments)
        _validate_string_map("extra_headers", overrides.get("extra_headers"))
        _validate_string_map("extra_query", overrides.get("extra_query"))
        return overrides


@stable(since=V1_0_0)
class OpenAISetupConfiguration(OpenAICompatibleSetupConfiguration):
    """Initialization parameters for the OpenAI Chat Completions setup."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        DEFAULT_OPENAI_MODEL,
        constraint=NonBlank(),
        description="OpenAI model name.",
    )
    TOP_P: Annotated[ResourceOption[float], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "top_p",
            float,
            constraint=NumericRange.closed(0.0, 1.0),
            description="Nucleus sampling probability. Omit to use the model default.",
        )
    )
    STORE: Annotated[ResourceOption[bool], Experimental(since=V1_0_0)] = ResourceOption(
        "store", bool, False, description="Store the completion for later retrieval."
    )

    OPTIONS = (MODEL, TOP_P, *OpenAICompatibleSetupConfiguration.OPTIONS, STORE)


class OpenAICompatibleChatModelSetup(BaseChatModelSetup):
    """Common request handling for OpenAI-compatible Chat Completions clients."""

    _setup_configuration: ClassVar[type[OpenAICompatibleSetupConfiguration]]

    extra_headers: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=OpenAICompatibleSetupConfiguration.EXTRA_HEADERS.get_description(),
    )
    extra_query: dict[str, str] | None = Field(
        default=None,
        repr=False,
        description=OpenAICompatibleSetupConfiguration.EXTRA_QUERY.get_description(),
    )
    timeout: float | None = Field(
        default=None,
        description=OpenAICompatibleSetupConfiguration.TIMEOUT.get_description(),
    )
    temperature: float | None = Field(
        default=None,
        description=OpenAICompatibleSetupConfiguration.TEMPERATURE.get_description(),
    )
    max_completion_tokens: int | None = Field(
        default=None,
        description=OpenAICompatibleSetupConfiguration.MAX_COMPLETION_TOKENS.get_description(),
    )
    top_p: float | None = None
    parallel_tool_calls: bool | None = Field(
        default=None,
        description=OpenAICompatibleSetupConfiguration.PARALLEL_TOOL_CALLS.get_description(),
    )
    strict: bool = Field(
        default=OpenAICompatibleSetupConfiguration.STRICT.get_default_value(),
        description=OpenAICompatibleSetupConfiguration.STRICT.get_description(),
    )
    reasoning_effort: _ReasoningEffort | None = Field(
        default=None,
        description=OpenAICompatibleSetupConfiguration.REASONING_EFFORT.get_description(),
    )


class OpenAIChatModelSetup(OpenAICompatibleChatModelSetup):
    """The settings for the OpenAI LLM.

    Attributes:
    ----------
    connection : str
        Name of the referenced connection. (Inherited from BaseChatModelSetup)
    model : str
        The OpenAI model to use. Defaults to ``DEFAULT_OPENAI_MODEL``.
    prompt : Optional[Union[Prompt, str]]
        Prompt template or string for the model. (Inherited from BaseChatModelSetup)
    tools : Optional[List[str]]
        List of available tools to use in the chat. (Inherited from BaseChatModelSetup)
    temperature : Optional[float]
        The temperature to use during generation.
    max_completion_tokens : Optional[int]
        The maximum number of tokens to generate.
    top_p : Optional[float]
        Nucleus sampling probability between 0 and 1.
    parallel_tool_calls : Optional[bool]
        Allow the model to request multiple tool calls in one turn.
    store : bool
        Store the completion for later retrieval. Defaults to False.
    extra_headers : Optional[Dict[str, str]]
        HTTP headers that override matching connection defaults.
    extra_query : Optional[Dict[str, str]]
        Additional URL query parameters.
    timeout : Optional[float]
        Override the connection timeout in seconds. Zero disables timeouts.
    additional_kwargs : Dict[str, Any]
        Additional request body fields for the OpenAI API.
    strict : bool
        Whether to enforce strict schemas for function tools.
    reasoning_effort : Optional[str]
        The effort to use for reasoning models. Unset by default, with one
        exception: OpenAI documents some models as calling functions through Chat
        Completions only with ``reasoning_effort`` set to ``"none"`` (``gpt-6-luna``
        and ``gpt-6-sol``). ``chat`` sends ``"none"`` on a request to one of these
        models that carries at least one tool, counting the tools added for skills
        and sub-agents, unless ``reasoning_effort`` is configured here, as an
        ``additional_kwargs`` entry, or for the call. The model and the tools are the
        request's own, so a per-call ``model`` or ``tools`` decides. A configured
        value is always sent as given.
    """

    _setup_configuration: ClassVar[type[OpenAISetupConfiguration]] = (
        OpenAISetupConfiguration
    )

    store: bool = Field(
        default=OpenAISetupConfiguration.STORE.get_default_value(),
        description=OpenAISetupConfiguration.STORE.get_description(),
    )

    @override
    def chat(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None = _EMPTY_PROMPT_ARGS,
        *,
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        schema_instruction: str | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Apply overrides before choosing the model's tool-call reasoning default."""
        request_tools = self.tools if tools is None else tools
        request_model = kwargs.get("model", self.model)
        if (
            request_tools
            and request_model in _MODELS_CALLING_TOOLS_ONLY_WITHOUT_REASONING
            and "reasoning_effort" not in kwargs
            and self.reasoning_effort is None
        ):
            kwargs["reasoning_effort"] = "none"
        return super().chat(
            messages,
            prompt_args,
            tools=tools,
            output_schema=output_schema,
            schema_instruction=schema_instruction,
            **kwargs,
        )
