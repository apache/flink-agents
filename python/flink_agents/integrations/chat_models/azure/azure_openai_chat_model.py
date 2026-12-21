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
from typing import Any, ClassVar, Dict, List, Mapping, Sequence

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
    NativeStructuredOutputSupport,
)
from flink_agents.api.chat_result import ChatResult, TokenUsage
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import stable
from flink_agents.api.tools.tool import Tool
from flink_agents.integrations.chat_models.chat_model_utils import to_openai_tool
from flink_agents.integrations.chat_models.openai.openai_chat_model import (
    MAX_OPENAI_RETRIES,
    MAX_OPENAI_TIMEOUT_SECONDS,
    OpenAICompatibleConnectionConfiguration,
)
from flink_agents.integrations.chat_models.openai.openai_utils import (
    convert_from_openai_message,
    convert_to_openai_messages,
)

logger = logging.getLogger(__name__)

_RESERVED_KWARG_KEYS = frozenset(
    {
        "model",
        "model_of_azure_deployment",
        "temperature",
        "max_completion_tokens",
        "logprobs",
    }
)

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


@stable(since=V1_0_0)
class AzureOpenAIConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for an Azure OpenAI connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.AZURE_OPENAI_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key", str, required=True, description="Azure OpenAI API key."
    )
    API_VERSION: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_version", str, required=True, description="Azure OpenAI REST API version."
    )
    AZURE_ENDPOINT: ClassVar[ResourceOption[str]] = ResourceOption(
        "azure_endpoint",
        str,
        required=True,
        description="Azure OpenAI resource or gateway URL.",
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = (
        OpenAICompatibleConnectionConfiguration.TIMEOUT
    )
    MAX_RETRIES: ClassVar[ResourceOption[int]] = (
        OpenAICompatibleConnectionConfiguration.MAX_RETRIES
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Check required strings before resource option conversion."""
        for option in (self.API_KEY, self.API_VERSION, self.AZURE_ENDPOINT):
            key = option.get_key()
            value = arguments.get(key)
            if not isinstance(value, str) or not value.strip():
                # A model-level error would include the entire input and its API key.
                raise ValidationError.from_exception_data(
                    type(self).__name__,
                    [
                        {
                            "type": "value_error",
                            "loc": (key,),
                            "ctx": {"error": "expected a non-blank string"},
                        }
                    ],
                )
        super().__init__(arguments)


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
            ``response_format`` conflicts with it and raises ``ValueError``.
        **kwargs : Any
            Additional parameters passed to the model service (e.g., temperature,
            max_completion_tokens, etc.)

        Returns:
        -------
        ChatResult
            Model response message. When the response carries a finish reason,
            it is available as ``ChatResult.finish_reason``.
        """
        # Snapshotted before the pops below, so the feasibility check is asked with
        # the parameters as they arrived rather than with a mapping this path has
        # already stripped. No term of today's answer reads them; the shape is what
        # keeps a term added later from answering about a request other than the one
        # being built.
        raw_kwargs = dict(kwargs)

        tool_specs = None
        if tools is not None:
            tool_specs = [to_openai_tool(metadata=tool.metadata) for tool in tools]

        # Extract model (azure_deployment) and model_of_azure_deployment from kwargs.
        # The backing model labels token metrics and is never sent to the provider.
        azure_deployment = kwargs.pop("model", "")
        if not azure_deployment:
            msg = "model is required for Azure OpenAI API calls"
            raise ValueError(msg)
        model_of_azure_deployment = kwargs.pop("model_of_azure_deployment", None)
        additional_kwargs = kwargs.pop("additional_kwargs", None) or {}

        collisions = _RESERVED_KWARG_KEYS & additional_kwargs.keys()
        if collisions:
            msg = (
                f"additional_kwargs must not contain reserved typed fields: "
                f"{sorted(collisions)}. Set these via the corresponding "
                f"Setup field instead."
            )
            raise ValueError(msg)

        # Native structured output applies only for a BaseModel schema on an
        # api-version at or above the floor; a RowTypeInfo schema carries no
        # response_format.
        #
        # The feasibility check is shared with the structured-output query rather than
        # restated, so the branch applies whenever the query answers other than
        # INFEASIBLE. Model capability is not asked: a caller that hands this
        # connection a schema has already chosen to send it.
        if self._can_apply_native_structured_output(output_schema, tools, raw_kwargs):
            native_model = native_output_model(output_schema)
            # Tested before the schema is rendered. A caller who supplies both a schema
            # and a response_format has a conflict to resolve whatever the schema turns
            # out to render to, and reporting a render failure instead would describe
            # the wrong problem. The name is read off the model class, so this needs no
            # rendered document.
            caller_response_format = (
                "response_format" in kwargs or "response_format" in additional_kwargs
            )
            if caller_response_format:
                msg = (
                    f"The {native_model.__name__} output schema "
                    f"is sent as response_format on deployment "
                    f"'{azure_deployment}', so response_format must not also be "
                    f"passed as a kwarg or in additional_kwargs. Remove that "
                    f"value, or omit output_schema to set response_format "
                    f"directly."
                )
                raise ValueError(msg)
            kwargs["response_format"] = _native_response_format(output_schema)

        response = self.client.chat.completions.create(
            # Azure OpenAI APIs use Azure deployment name as the model parameter
            model=azure_deployment,
            messages=convert_to_openai_messages(messages),
            tools=tool_specs or NOT_GIVEN,
            **kwargs,
            **additional_kwargs,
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
    """The settings for the Azure OpenAI LLM.

    Attributes:
    ----------
    connection : str
        Name of the referenced connection. (Inherited from BaseChatModelSetup)
    model : str
        Name of OpenAI model deployment on Azure. (Inherited from BaseChatModelSetup)
    prompt : Optional[Union[Prompt, str]
        Prompt template or string for the model. (Inherited from BaseChatModelSetup)
    tools : Optional[List[str]]
        List of available tools to use in the chat. (Inherited from BaseChatModelSetup)
    model_of_azure_deployment : Optional[str]
        The underlying model name of the Azure deployment (e.g., 'gpt-4').
        Used for token counting and cost calculation. It is also the name native
        structured-output capability is judged on, since the deployment name carries
        no model information. Leaving it unset means no deployment is judged capable.
    temperature : Optional[float]
        What sampling temperature to use, between 0 and 2. Higher values like 0.8
        will make the output more random, while lower values like 0.2 will make it
        more focused and deterministic.
        Not supported by reasoning models (e.g. gpt-5, o-series).
    max_completion_tokens : Optional[int]
        An upper bound for the number of tokens that can be generated for a
        completion, including visible output tokens and reasoning tokens. Sent as
        ``max_completion_tokens``. For a deployment that only accepts
        ``max_tokens``, leave this unset and pass ``max_tokens`` in
        ``additional_kwargs``.
    logprobs : Optional[bool]
        Whether to return log probabilities of the output tokens or not. If true,
        returns the log probabilities of each output token returned in the content
        of message.
    additional_kwargs : Dict[str, Any]
        Additional kwargs for the Azure OpenAI API.
    """

    model_of_azure_deployment: str | None = Field(
        default=None,
        description="The underlying model name of the Azure deployment (e.g., 'gpt-4', "
        "'gpt-35-turbo'). Used for token counting and cost calculation. "
        "Required for token metrics tracking. Also the name native structured-output "
        "capability is judged on; when unset, no deployment is judged capable.",
    )
    temperature: float | None = Field(
        default=None,
        description="What sampling temperature to use, between 0 and 2. Higher values like 0.8 will make the output "
        "more random, while lower values like 0.2 will make it more focused and deterministic. "
        "Not supported by reasoning models (e.g. gpt-5, o-series).",
        ge=0.0,
        le=2.0,
    )
    max_completion_tokens: int | None = Field(
        default=None,
        description="An upper bound for the number of tokens that can be generated for a completion, including "
        "visible output tokens and reasoning tokens. For a deployment that only accepts max_tokens, leave this "
        "unset and pass max_tokens in additional_kwargs.",
        gt=0,
    )
    logprobs: bool | None = Field(
        description="Whether to return log probabilities of the output tokens or not. If true, returns the log "
        "probabilities of each output token returned in the content of message.",
        default=False,
    )
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=dict, description="Additional kwargs for the Azure OpenAI API."
    )

    def __init__(
        self,
        *,
        model: str,
        model_of_azure_deployment: str | None = None,
        temperature: float | None = None,
        max_completion_tokens: int | None = None,
        logprobs: bool | None = False,
        additional_kwargs: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        """Init method."""
        additional_kwargs = additional_kwargs or {}
        if not model_of_azure_deployment:
            logger.warning(
                "model_of_azure_deployment is not set; token usage metrics will "
                "not be recorded for this Azure OpenAI deployment '%s'.",
                model,
            )
        super().__init__(
            model=model,
            model_of_azure_deployment=model_of_azure_deployment,
            temperature=temperature,
            max_completion_tokens=max_completion_tokens,
            logprobs=logprobs,
            additional_kwargs=additional_kwargs,
            **kwargs,
        )

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return chat model settings."""
        base_kwargs = {
            "model": self.model,
            "model_of_azure_deployment": self.model_of_azure_deployment,
            "logprobs": self.logprobs,
        }
        if self.temperature is not None:
            base_kwargs["temperature"] = self.temperature
        if self.max_completion_tokens is not None:
            base_kwargs["max_completion_tokens"] = self.max_completion_tokens
        if self.additional_kwargs:
            base_kwargs["additional_kwargs"] = self.additional_kwargs
        return base_kwargs
