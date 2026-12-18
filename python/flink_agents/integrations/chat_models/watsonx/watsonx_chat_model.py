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
import ast
import contextlib
import json
import logging
import os
import time
import uuid
from copy import deepcopy
from typing import Annotated, Any, ClassVar, Dict, List, Mapping, Sequence

import httpx
from ibm_watsonx_ai import APIClient, Credentials
from ibm_watsonx_ai.foundation_models import ModelInference
from ibm_watsonx_ai.wml_client_error import ApiRequestFailure
from pydantic import Field, PrivateAttr, ValidationError
from typing_extensions import override

from flink_agents.api.agents.types import (
    OutputSchema,
    native_output_model,
    render_output_schema,
)
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import (
    ChatMessage,
    MessageRole,
    ReasoningBlock,
    TextBlock,
    ToolCallBlock,
    UnsupportedContentBlockError,
)
from flink_agents.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
    NativeStructuredOutputSupport,
)
from flink_agents.api.chat_result import ChatResult, TokenUsage
from flink_agents.api.configuration import NumericRange
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental, stable
from flink_agents.api.tools.tool import Tool
from flink_agents.integrations.chat_models.chat_model_utils import to_openai_tool

logger = logging.getLogger(__name__)

DEFAULT_MODEL = "ibm/granite-4-h-small"
DEFAULT_REQUEST_TIMEOUT = 120.0
DEFAULT_MAX_RETRIES = 3
RETRYABLE_STATUS_CODES = frozenset({408, 429, 500, 502, 503, 504})
REQUEST_OWNED_PARAMS = frozenset(
    {"model_id", "messages", "tools", "output_schema", "project_id", "space_id"}
)


def _check_flat_parameters(parameters: Mapping[str, Any]) -> None:
    """Reject nested or framework-owned parameters in a flat request."""
    if "additional_kwargs" in parameters:
        msg = "additional_kwargs is only allowed during setup initialization."
        raise ValueError(msg)
    collisions = REQUEST_OWNED_PARAMS & parameters.keys()
    if collisions:
        msg = f"Request parameters must not contain framework-owned fields: {sorted(collisions)}."
        raise ValueError(msg)


def _require_model(model: Any) -> str:
    if not isinstance(model, str) or not model.strip():
        msg = "'model' must be a non-blank string."
        raise ValueError(msg)
    return model


def _normalize(value: str | None) -> str | None:
    if value is None or not value.strip():
        return None
    return value.strip()


def _retry_delay_seconds(attempt: int, response: httpx.Response | None) -> float:
    """Return capped exponential backoff, honoring a numeric Retry-After header."""
    backoff = min(2**attempt, 10)
    if response is not None:
        retry_after = response.headers.get("Retry-After")
        if retry_after is not None:
            with contextlib.suppress(ValueError):
                return max(backoff, min(float(retry_after.strip()), 30))
    return backoff


def convert_to_watsonx_messages(
    messages: Sequence[ChatMessage],
) -> List[Dict[str, Any]]:
    """Convert framework messages to the watsonx.ai chat format."""
    watsonx_messages: List[Dict[str, Any]] = []
    for message in messages:
        role = message.role
        blocks = (
            message.blocks[0].blocks if role == MessageRole.TOOL else message.blocks
        )
        for block in blocks:
            if not isinstance(block, TextBlock | ReasoningBlock | ToolCallBlock):
                provider = "watsonx"
                raise UnsupportedContentBlockError.for_block(
                    provider, block, "unsupported message content"
                )

        if role == MessageRole.ASSISTANT:
            assistant_message: Dict[str, Any] = {"role": "assistant"}
            if message.text:
                assistant_message["content"] = message.text
            if message.tool_calls:
                assistant_message["tool_calls"] = [
                    _convert_to_watsonx_tool_call(tool_call)
                    for tool_call in message.tool_calls
                ]
            watsonx_messages.append(assistant_message)
        elif role == MessageRole.TOOL:
            tool_call_id = message.blocks[0].call_id
            watsonx_messages.append(
                {
                    "role": "tool",
                    "content": "".join(
                        b.text for b in blocks if isinstance(b, TextBlock)
                    ),
                    "tool_call_id": tool_call_id,
                }
            )
        else:
            watsonx_messages.append({"role": role.value, "content": message.text})
    return watsonx_messages


def _parse_tool_arguments(args: Any) -> Dict[str, Any]:
    """Parse model-emitted tool arguments, including common malformed variants."""
    if args is None or args == "":
        return {}
    raw = args
    for _ in range(3):
        if not isinstance(args, str):
            break
        try:
            args = json.loads(args)
        except ValueError:
            with contextlib.suppress(Exception):
                literal = ast.literal_eval(args)
                if isinstance(literal, dict):
                    args = literal
            break
    if not isinstance(args, dict):
        msg = (
            "Failed to parse tool call arguments returned by watsonx.ai "
            f"as a JSON object: {raw!r}"
        )
        raise TypeError(msg)
    return args


def _convert_to_watsonx_tool_call(tool_call: ToolCallBlock) -> Dict[str, Any]:
    """Convert a typed tool call to the provider format."""
    return {
        "id": tool_call.call_id,
        "type": "function",
        "function": {"name": tool_call.name, "arguments": json.dumps(tool_call.input)},
    }


def _native_response_format(
    output_schema: OutputSchema | None,
) -> Dict[str, Any] | None:
    """Build the ``response_format`` for a native structured-output request.

    Returns ``None``, leaving the request unchanged, unless the schema is a
    ``BaseModel`` subclass.

    Rendering goes through the shared helper, which raises ``TypeError`` naming the
    schema class and the remedy when the model has no JSON Schema.
    """
    model = native_output_model(output_schema)
    if model is None:
        return None
    return {
        "type": "json_schema",
        "json_schema": {
            "name": model.__name__,
            "schema": render_output_schema(model, lambda m: m.model_json_schema()),
            "strict": True,
        },
    }


@stable(since=V1_0_0)
class WatsonxConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for the IBM watsonx.ai chat connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.WATSONX_CONNECTION

    URL: ClassVar[ResourceOption[str]] = ResourceOption(
        "url",
        str,
        required=True,
        description="watsonx.ai service endpoint. Falls back to WATSONX_URL.",
    )
    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key",
        str,
        description="IBM Cloud API key or WATSONX_API_KEY. Use either api_key or token.",
    )
    TOKEN: ClassVar[ResourceOption[str]] = ResourceOption(
        "token",
        str,
        description="Bearer token or WATSONX_TOKEN. Use either token or api_key.",
    )
    PROJECT_ID: ClassVar[ResourceOption[str]] = ResourceOption(
        "project_id",
        str,
        description="Project ID or WATSONX_PROJECT_ID. Use either project_id or space_id.",
    )
    SPACE_ID: ClassVar[ResourceOption[str]] = ResourceOption(
        "space_id",
        str,
        description="Deployment space ID or WATSONX_SPACE_ID. Use either space_id or project_id.",
    )
    REQUEST_TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "request_timeout",
        float,
        DEFAULT_REQUEST_TIMEOUT,
        constraint=NumericRange.greater_than(0.0),
        description="Timeout in seconds for chat requests to watsonx.ai.",
    )
    MAX_RETRIES: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_retries",
        int,
        DEFAULT_MAX_RETRIES,
        constraint=NumericRange.closed(0, 2_147_483_647),
        description="Maximum retries after the first attempt. Zero disables transient retries.",
    )

    @classmethod
    def _invalid_option(cls, message: str, *, key: str) -> ValidationError:
        # A model-level ValueError would include the full input, including
        # credentials, when constructed through model_validate().
        return ValidationError.from_exception_data(
            cls.__name__,
            [{"type": "value_error", "loc": (key,), "ctx": {"error": message}}],
        )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Resolve each environment fallback before checking credentials and scope."""
        resolved = dict(arguments)
        for key in ("url", "api_key", "token", "project_id", "space_id"):
            value = resolved.get(key)
            if value is not None and not isinstance(value, str):
                msg = f"{key}: expected a string"
                raise self._invalid_option(msg, key=key)
            resolved[key] = _normalize(value) or _normalize(
                os.environ.get(f"WATSONX_{key.upper()}")
            )

        if not resolved["url"] or not resolved["url"].rstrip("/"):
            msg = (
                "watsonx.ai url is not provided. Please pass it as an argument "
                "or set the 'WATSONX_URL' environment variable."
            )
            raise self._invalid_option(msg, key="url")
        if not resolved["api_key"] and not resolved["token"]:
            msg = (
                "watsonx.ai credentials are not provided. Please pass 'api_key' "
                "or 'token' as an argument, or set the 'WATSONX_API_KEY' or "
                "'WATSONX_TOKEN' environment variable."
            )
            raise self._invalid_option(msg, key="api_key")
        if resolved["api_key"] and resolved["token"]:
            msg = (
                "watsonx.ai api_key and token cannot both be provided. Please configure "
                "exactly one credential source."
            )
            raise self._invalid_option(msg, key="api_key")
        if not resolved["project_id"] and not resolved["space_id"]:
            msg = (
                "watsonx.ai project or space is not provided. Please pass "
                "'project_id' or 'space_id' as an argument, or set the "
                "'WATSONX_PROJECT_ID' or 'WATSONX_SPACE_ID' environment variable."
            )
            raise self._invalid_option(msg, key="project_id")
        if resolved["project_id"] and resolved["space_id"]:
            msg = (
                "watsonx.ai project and space cannot both be provided. Please configure "
                "exactly one of 'project_id' or 'space_id'."
            )
            raise self._invalid_option(msg, key="project_id")

        super().__init__(resolved)


class WatsonxChatModelConnection(BaseChatModelConnection):
    """Connection to the IBM watsonx.ai chat API."""

    _configuration: ClassVar[type[WatsonxConnectionConfiguration]] = (
        WatsonxConnectionConfiguration
    )

    url: str = Field(description=WatsonxConnectionConfiguration.URL.get_description())
    api_key: str | None = Field(
        default=None,
        repr=False,
        description=WatsonxConnectionConfiguration.API_KEY.get_description(),
    )
    token: str | None = Field(
        default=None,
        repr=False,
        description=WatsonxConnectionConfiguration.TOKEN.get_description(),
    )
    project_id: str | None = Field(
        default=None,
        description=WatsonxConnectionConfiguration.PROJECT_ID.get_description(),
    )
    space_id: str | None = Field(
        default=None,
        description=WatsonxConnectionConfiguration.SPACE_ID.get_description(),
    )
    request_timeout: float = Field(
        default=WatsonxConnectionConfiguration.REQUEST_TIMEOUT.get_default_value(),
        description=WatsonxConnectionConfiguration.REQUEST_TIMEOUT.get_description(),
    )
    max_retries: int = Field(
        default=WatsonxConnectionConfiguration.MAX_RETRIES.get_default_value(),
        description=WatsonxConnectionConfiguration.MAX_RETRIES.get_description(),
    )

    _client: APIClient | None = PrivateAttr(default=None)
    _http_client: httpx.Client | None = PrivateAttr(default=None)
    _models: Dict[str, ModelInference] = PrivateAttr(default_factory=dict)

    def __init__(
        self,
        *,
        url: str | None = None,
        api_key: str | None = None,
        token: str | None = None,
        project_id: str | None = None,
        space_id: str | None = None,
        request_timeout: float = WatsonxConnectionConfiguration.REQUEST_TIMEOUT.get_default_value(),
        max_retries: int = WatsonxConnectionConfiguration.MAX_RETRIES.get_default_value(),
        **kwargs: Any,
    ) -> None:
        """Initialize the connection."""
        kwargs.update(
            url=url,
            api_key=api_key,
            token=token,
            project_id=project_id,
            space_id=space_id,
            request_timeout=request_timeout,
            max_retries=max_retries,
        )
        super().__init__(**self._configuration._parse_resource_arguments(kwargs))

    @property
    def client(self) -> APIClient:
        """Return the lazily initialized API client."""
        if self._client is None:
            credential_kwargs: Dict[str, Any] = {"url": self.url}
            if self.api_key:
                credential_kwargs["api_key"] = self.api_key
            if self.token:
                credential_kwargs["token"] = self.token
            self._http_client = httpx.Client(timeout=self.request_timeout)
            self._client = APIClient(
                credentials=Credentials(**credential_kwargs),
                project_id=self.project_id,
                space_id=self.space_id,
                httpx_client=self._http_client,
            )
        return self._client

    @override
    def close(self) -> None:
        """Close the underlying HTTP client."""
        self._models = {}
        self._client = None
        if self._http_client is not None:
            with contextlib.suppress(Exception):
                self._http_client.close()
            self._http_client = None

    def _get_model(self, model: str) -> ModelInference:
        if model not in self._models:
            self._models[model] = ModelInference(
                model_id=model,
                api_client=self.client,
                project_id=self.project_id,
                space_id=self.space_id,
                max_retries=0,
            )
        return self._models[model]

    def _chat_with_retry(self, model_name: str, **chat_kwargs: Any) -> Dict[str, Any]:
        """Call chat with retries for selected HTTP statuses and transport failures.

        Retries use capped exponential backoff and honor a numeric ``Retry-After``
        response header.
        """
        attempt = 0
        while True:
            try:
                return self._get_model(model_name).chat(**chat_kwargs)
            except (ApiRequestFailure, httpx.TransportError) as e:  # noqa: PERF203
                response = getattr(e, "response", None)
                status = getattr(response, "status_code", None)
                retryable = isinstance(e, httpx.TransportError) or (
                    status in RETRYABLE_STATUS_CODES
                )
                if attempt >= self.max_retries or not retryable:
                    raise
                delay = _retry_delay_seconds(attempt, response)
                logger.warning(
                    "watsonx.ai chat request for model %s failed with %s; "
                    "retry %d/%d in %ds",
                    model_name,
                    status if status is not None else type(e).__name__,
                    attempt + 1,
                    self.max_retries,
                    delay,
                )
                time.sleep(delay)
                attempt += 1

    @override
    def supports_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> NativeStructuredOutputSupport:
        """``NATIVE_RECOMMENDED`` whenever the request is feasible, for any model.

        Feasibility comes from the same helper ``chat`` uses to decide its native
        branch. Capability is deliberately independent of the model. The constraint is
        applied by the serving runtime, through vLLM guided decoding, rather than by a
        per-model capability. IBM states that chat API support requires the vLLM
        runtime, on its pages about inferencing *custom* foundation models; it does not
        state in so many words that its own provided models are served the same way.
        That last step rests instead on the chat request body exposing vLLM's
        guided-decoding parameters verbatim.

        There is no allowlist because IBM publishes no per-model structured-output
        signal to key on: the foundation-model comparison table has columns for chat
        and tool interaction and none for structured output, and the model-specs API
        exposes no such flag. A list written here would encode a gate nobody documents
        and would report ``FEASIBLE`` for models that do work.
        """
        if not self._can_apply_native_structured_output(
            output_schema, tools, model_kwargs
        ):
            return NativeStructuredOutputSupport.INFEASIBLE
        return NativeStructuredOutputSupport.NATIVE_RECOMMENDED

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
        prompt-engineering fallback. Since this connection's capability is
        unconditional, the schema form is the whole of what it can report infeasible.

        A caller-supplied ``response_format`` is deliberately not a condition: the
        branch answers that conflict by raising rather than by skipping, so a caller
        that asked here first can still be met with an exception. Reporting the
        conflict infeasible instead would turn a documented error into a silently
        unconstrained request. Rendering raises likewise, on a ``BaseModel`` that
        carries no JSON Schema, so a ``True`` is not a promise the call succeeds.

        Neither the tools nor the parameters are read: this connection sends a native
        schema alongside bound tools, and the one parameter that would bear on the
        answer is the model, which is the capability question this excludes.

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
            ``True`` if ``output_schema`` wraps a ``BaseModel`` subclass.
        """
        return native_output_model(output_schema) is not None

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Process a sequence of messages, and return a response.

        Direct callers must supply a model and valid, flat parameters. Use
        ``WatsonxChatModelSetup.chat()`` for type conversion and range checks.
        Only the boolean ``True`` enables reasoning extraction here.

        A ``BaseModel`` ``output_schema`` is sent as the ``response_format`` request
        parameter. Any other schema form, notably a ``RowTypeInfo``, has no native
        translation here and keeps the prompt-engineering fallback. Where the schema
        is sent natively, a caller-supplied ``response_format`` carrying a value
        conflicts with it and raises ``ValueError``. Declaring the parameter keeps a
        caller-supplied schema out of ``**kwargs``, which is forwarded to the
        provider SDK.

        When the response carries a finish reason, it is available verbatim as
        ``ChatResult.finish_reason``; the key is absent when the provider
        reports none.
        """
        # Media blocks are not sent yet; fail rather than drop them (#1059).
        UnsupportedContentBlockError.reject_media("IBM watsonx.ai", messages)
        # Snapshotted before the pops below, so the feasibility check is asked with
        # the parameters as they arrived rather than with a mapping this path has
        # already stripped. No term of today's answer reads them; the shape is what
        # keeps a term added later from answering about a request other than the one
        # being built.
        raw_kwargs = dict(kwargs)

        model_name = _require_model(kwargs.pop("model", None))
        tool_choice = kwargs.pop("tool_choice", None)
        tool_choice_option = kwargs.pop("tool_choice_option", None)
        extract_reasoning = kwargs.pop("extract_reasoning", False) is True
        _check_flat_parameters(kwargs)
        request_params = {
            key: value for key, value in kwargs.items() if value is not None
        }

        # Native structured output applies only for a BaseModel schema; any other
        # schema form, such as a RowTypeInfo wrapped in OutputSchema, keeps the
        # prompt-engineering fallback.
        #
        # Feasibility is asked rather than restated, so a caller asking the same
        # question gets the answer this branch acts on.
        if self._can_apply_native_structured_output(output_schema, tools, raw_kwargs):
            native_model = native_output_model(output_schema)
            if "response_format" in request_params:
                msg = (
                    f"The {native_model.__name__} output schema is sent as"
                    " response_format. Remove the caller's response_format or omit"
                    " output_schema to set response_format directly."
                )
                raise ValueError(msg)
            # The SDK merges params into the request body at its root, so the derived
            # schema travels as the request field it is rather than as a sampling
            # option.
            request_params["response_format"] = _native_response_format(output_schema)

        tool_specs: List[Dict[str, Any]] | None = (
            [to_openai_tool(metadata=tool.metadata) for tool in tools]
            if tools
            else None
        )

        response = self._chat_with_retry(
            model_name,
            messages=convert_to_watsonx_messages(messages),
            tools=tool_specs,
            tool_choice=tool_choice,
            tool_choice_option=tool_choice_option,
            params=request_params or None,
        )

        choice = response["choices"][0]
        finish_reason = choice.get("finish_reason")
        if finish_reason not in (None, "stop", "tool_calls"):
            logger.warning(
                "watsonx.ai chat for model %s finished with reason '%s'; "
                "the response may be truncated or incomplete",
                model_name,
                finish_reason,
            )
        message = choice["message"]
        content = message.get("content") or ""
        blocks = []
        if extract_reasoning and content:
            content, reasoning = self._extract_reasoning(content)
            if reasoning:
                blocks.append(ReasoningBlock(text=reasoning))
        if content:
            blocks.append(TextBlock(text=content))
        for call in message.get("tool_calls") or []:
            function = call["function"]
            blocks.append(
                ToolCallBlock(
                    call_id=call.get("id") or str(uuid.uuid4()),
                    name=function["name"],
                    input=_parse_tool_arguments(function.get("arguments")),
                )
            )
        usage = response.get("usage")
        return ChatResult(
            message=ChatMessage.assistant(blocks),
            model=model_name,
            response_id=response.get("id"),
            usage=TokenUsage(
                prompt_tokens=usage.get("prompt_tokens"),
                completion_tokens=usage.get("completion_tokens"),
            )
            if usage
            else None,
            finish_reason=choice.get("finish_reason"),
        )


@stable(since=V1_0_0)
class WatsonxSetupConfiguration(BaseChatModelSetupConfiguration):
    """Initialization parameters for the IBM watsonx.ai chat setup."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.WATSONX_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        DEFAULT_MODEL,
        description="watsonx.ai model ID. Omit or set to null to use the default.",
    )
    TEMPERATURE: ClassVar[ResourceOption[float]] = ResourceOption(
        "temperature",
        float,
        constraint=NumericRange.closed(0.0, 2.0),
        description="Sampling temperature between 0 and 2 inclusive. Omit to use the model default.",
    )
    MAX_COMPLETION_TOKENS: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_completion_tokens",
        int,
        constraint=NumericRange.closed(0, 2_147_483_647),
        description="Maximum completion tokens. Zero uses the model's configured maximum.",
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        {},
        description="Additional watsonx.ai parameters overriding named setup parameters.",
    )
    EXTRACT_REASONING: Annotated[ResourceOption[bool], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "extract_reasoning",
            bool,
            False,
            description="Extract reasoning blocks from the response text.",
        )
    )

    _MODEL_KEYS = ("model", "temperature", "max_completion_tokens", "extract_reasoning")

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Merge named parameters before validating their effective values."""
        _reject_max_tokens(arguments)
        merged = dict(arguments)
        raw = merged.get("additional_kwargs")
        if isinstance(raw, Mapping):
            extras = dict(raw)
            _reject_max_tokens(extras)
            if any(not isinstance(key, str) for key in extras):
                msg = "additional_kwargs: expected string keys"
                raise ValueError(msg)
            _check_flat_parameters(extras)
            for key in self._MODEL_KEYS:
                if key in extras:
                    merged[key] = extras.pop(key)
            merged["additional_kwargs"] = deepcopy(extras)

        model = merged.get("model")
        if model is None:
            merged.pop("model", None)
        elif not isinstance(model, str):
            msg = "model: expected a string"
            raise ValueError(msg)
        elif not model.strip():
            msg = "Chat model setup model must not be blank."
            raise ValueError(msg)
        super().__init__(merged)


def _reject_max_tokens(parameters: Mapping[str, Any]) -> None:
    if "max_tokens" in parameters:
        msg = "Use max_completion_tokens instead of max_tokens."
        raise ValueError(msg)


class _WatsonxRequestOptions(ResourceConfiguration):
    """Parse just the supplied overrides, without revalidating the setup."""

    MODEL = WatsonxSetupConfiguration.MODEL
    TEMPERATURE = WatsonxSetupConfiguration.TEMPERATURE
    MAX_COMPLETION_TOKENS = WatsonxSetupConfiguration.MAX_COMPLETION_TOKENS
    EXTRACT_REASONING = WatsonxSetupConfiguration.EXTRACT_REASONING


class WatsonxChatModelSetup(BaseChatModelSetup):
    """Chat model configuration for IBM watsonx.ai."""

    _setup_configuration: ClassVar[type[WatsonxSetupConfiguration]] = (
        WatsonxSetupConfiguration
    )
    model: str = Field(
        default=WatsonxSetupConfiguration.MODEL.get_default_value(),
        description=WatsonxSetupConfiguration.MODEL.get_description(),
    )
    temperature: float | None = Field(
        default=WatsonxSetupConfiguration.TEMPERATURE.get_default_value(),
        description=WatsonxSetupConfiguration.TEMPERATURE.get_description(),
    )
    max_completion_tokens: int | None = Field(
        default=WatsonxSetupConfiguration.MAX_COMPLETION_TOKENS.get_default_value(),
        description=WatsonxSetupConfiguration.MAX_COMPLETION_TOKENS.get_description(),
    )
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=WatsonxSetupConfiguration.ADDITIONAL_KWARGS.get_default_value,
        description=WatsonxSetupConfiguration.ADDITIONAL_KWARGS.get_description(),
    )
    extract_reasoning: bool = Field(
        default=WatsonxSetupConfiguration.EXTRACT_REASONING.get_default_value(),
        description=WatsonxSetupConfiguration.EXTRACT_REASONING.get_description(),
    )

    @override
    def chat(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None = None,
        *,
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Apply validated flat overrides for one request."""
        _reject_max_tokens(kwargs)
        _check_flat_parameters(kwargs)
        if "model" in kwargs:
            _require_model(kwargs["model"])
        overrides = kwargs.keys() & self._setup_configuration._MODEL_KEYS
        if overrides:
            parsed = _WatsonxRequestOptions.from_arguments(
                {key: kwargs[key] for key in overrides}
            )._as_arguments()
            kwargs.update({key: parsed[key] for key in overrides})
        return super().chat(
            messages, prompt_args, tools=tools, output_schema=output_schema, **kwargs
        )

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return the flat, validated model parameters for a new request."""
        parameters = deepcopy(self.additional_kwargs)
        for key in self._setup_configuration._MODEL_KEYS:
            value = getattr(self, key)
            if value is not None:
                parameters[key] = value
        return parameters
