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
import base64
import binascii
import logging
import uuid
from typing import Any, ClassVar, Dict, List, Mapping, Sequence

from anthropic import Anthropic, transform_schema
from anthropic._types import NOT_GIVEN
from anthropic.types import MessageParam, TextBlockParam, ToolParam
from pydantic import Field, PrivateAttr
from typing_extensions import override

from flink_agents.api.agents.types import (
    OutputSchema,
    contains_open_object,
    native_output_model,
    render_output_schema,
)
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import (
    Base64Source,
    ChatMessage,
    ContentBlock,
    DocumentBlock,
    ImageBlock,
    MediaBlock,
    MessageRole,
    ReasoningBlock,
    TextBlock,
    ToolCallBlock,
    UnsupportedContentBlockError,
    UrlSource,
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
from flink_agents.api.stability import stable
from flink_agents.api.tools.tool import Tool, ToolMetadata

logger = logging.getLogger(__name__)

_ANTHROPIC_METADATA = "anthropic"
_THINKING = "thinking"
_REDACTED_THINKING = "redacted_thinking"
_IMAGE_MEDIA_TYPES = frozenset({"image/jpeg", "image/png", "image/gif", "image/webp"})


def to_anthropic_tool(
    *, metadata: ToolMetadata, skip_length_check: bool = False
) -> ToolParam:
    """Convert to Anthropic tool: https://docs.anthropic.com/en/api/messages#body-tools."""
    if not skip_length_check and len(metadata.description) > 1024:
        msg = (
            "Tool description exceeds maximum length of 1024 characters. "
            "Please shorten your description or move it to the prompt."
        )
        raise ValueError(msg)
    return {
        "name": metadata.name,
        "description": metadata.description,
        "input_schema": metadata.get_parameters_dict(),
    }


def _unsupported(block: ContentBlock, reason: str) -> UnsupportedContentBlockError:
    return UnsupportedContentBlockError.for_block("Anthropic", block, reason)


def _essence(media_type: str) -> str:
    """The media type without parameters, lower-cased."""
    return media_type.split(";", 1)[0].strip().lower()


def _to_document_block(block: DocumentBlock) -> Dict[str, Any]:
    media_type = _essence(block.media_type)
    if media_type == "application/pdf":
        if isinstance(block.source, UrlSource):
            source = {"type": "url", "url": block.source.url}
        else:
            source = {
                "type": "base64",
                "media_type": "application/pdf",
                "data": block.source.data,
            }
    elif media_type == "text/plain" and isinstance(block.source, Base64Source):
        try:
            data = base64.b64decode(block.source.data, validate=True)
        except binascii.Error as e:
            msg = "A document block's base64 data could not be decoded."
            raise ValueError(msg) from e
        source = {
            "type": "text",
            "media_type": "text/plain",
            "data": data.decode("utf-8", errors="replace"),
        }
    else:
        raise _unsupported(
            block, "documents must be PDF, or Base64 plain text, for Anthropic"
        )
    document: Dict[str, Any] = {"type": "document", "source": source}
    if block.name is not None:
        document["title"] = block.name
    return document


def _to_media_block(block: MediaBlock) -> Dict[str, Any]:
    if isinstance(block, ImageBlock):
        media_type = _essence(block.media_type)
        if media_type not in _IMAGE_MEDIA_TYPES:
            raise _unsupported(block, "images must be JPEG, PNG, GIF or WebP")
        if isinstance(block.source, UrlSource):
            source = {"type": "url", "url": block.source.url}
        else:
            source = {
                "type": "base64",
                "media_type": media_type,
                "data": block.source.data,
            }
        return {"type": "image", "source": source}
    if isinstance(block, DocumentBlock):
        return _to_document_block(block)
    raise _unsupported(
        block, "Anthropic accepts images and PDF or plain-text documents only"
    )


def convert_to_anthropic_message(message: ChatMessage) -> MessageParam:
    """Convert ChatMessage to Anthropic MessageParam format.

    Only user messages and tool results can carry media: images (JPEG, PNG, GIF
    or WebP) and PDF documents by Base64 data or URL, and plain-text documents by
    Base64 data. A tool result's media goes into its tool_result content. Any
    other media, or media in an assistant message, raises
    UnsupportedContentBlockError.
    """
    blocks = (
        message.blocks[0].blocks if message.role == MessageRole.TOOL else message.blocks
    )
    content = []
    for block in blocks:
        if isinstance(block, TextBlock):
            content.append({"type": "text", "text": block.text})
        elif isinstance(block, MediaBlock):
            if message.role not in (MessageRole.USER, MessageRole.TOOL):
                reason = (
                    "only user messages and tool results can carry media, "
                    f"not {message.role.value} messages"
                )
                raise _unsupported(block, reason)
            content.append(_to_media_block(block))
        elif isinstance(block, ToolCallBlock):
            content.append(
                {
                    "type": "tool_use",
                    "id": block.call_id,
                    "name": block.name,
                    "input": block.input,
                }
            )
        elif isinstance(block, ReasoningBlock):
            native = block.metadata.get(_ANTHROPIC_METADATA)
            if native:
                native_block = dict(native)
                if native_block.get("type") == _THINKING:
                    native_block[_THINKING] = block.text
                content.append(native_block)
        else:
            provider = "Anthropic"
            raise UnsupportedContentBlockError.for_block(
                provider, block, "unsupported message content"
            )
    if message.role == MessageRole.TOOL:
        result = message.blocks[0]
        return {
            "role": "user",
            "content": [
                {
                    "type": "tool_result",
                    "tool_use_id": result.call_id,
                    "content": content,
                    "is_error": result.is_error,
                }
            ],
        }
    return {"role": message.role.value, "content": content}


def convert_to_anthropic_messages(
    messages: Sequence[ChatMessage],
) -> List[MessageParam]:
    """Convert user/assistant messages to Anthropic input messages.

    See: https://docs.anthropic.com/en/api/messages#body-messages
    """
    return [
        convert_to_anthropic_message(message)
        for message in messages
        if message.role in [MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL]
    ]


def convert_to_anthropic_system_prompts(
    messages: Sequence[ChatMessage],
) -> List[TextBlockParam]:
    """Convert system messages to Anthropic system prompts.

    See: https://docs.anthropic.com/en/api/messages#body-system
    """
    system_messages = [
        message for message in messages if message.role == MessageRole.SYSTEM
    ]
    return [
        TextBlockParam(type="text", text=message.text) for message in system_messages
    ]


# Models Anthropic documents native structured-output support for. Source of truth:
# https://platform.claude.com/docs/en/build-with-claude/structured-outputs
#
# The documented rule is generational rather than a per-snapshot list: structured
# outputs are generally available for Claude 4.5 and later models, and for Claude Mythos
# Preview. Names from the 4.6 generation onward carry no date and are pinned, so the
# name is itself the snapshot and is matched exactly.
#
# The three 4.5-generation names are aliases that front a dated snapshot, so a request
# may carry either the alias or the snapshot behind it and both have to match. Those
# match the alias itself or a name continuing with a "-" separator, which covers
# claude-sonnet-4-5-20250929. A name that extends the alias without that separator is
# a different minor version and is capable only if the exact set names it. The alias
# also has to retain the minor version: "claude-opus-4" would capture
# claude-opus-4-1-20250805, which predates the cutoff and is not capable.
#
# A name outside both sets reports not-capable, which the structured-output query
# reports as FEASIBLE rather than NATIVE_RECOMMENDED.
_NATIVE_STRUCTURED_OUTPUT_MODELS = frozenset(
    {
        "claude-opus-4-6",
        "claude-opus-4-7",
        "claude-opus-4-8",
        "claude-opus-5",
        "claude-sonnet-4-6",
        "claude-sonnet-5",
        "claude-fable-5",
        "claude-mythos-5",
        "claude-mythos-preview",
    }
)

_NATIVE_STRUCTURED_OUTPUT_ALIAS_PREFIXES = (
    "claude-opus-4-5",
    "claude-sonnet-4-5",
    "claude-haiku-4-5",
)


# Models Anthropic documents as rejecting assistant-message prefilling. Source of truth:
# https://platform.claude.com/docs/en/build-with-claude/working-with-messages#putting-words-in-claudes-mouth
#
# Prefilling is not supported from the Claude 4.6 generation onward, nor on Claude
# Mythos Preview, Claude Fable 5 or Claude Mythos 5; a request that prefills one of
# them is answered with a 400 rather than a completion. Anthropic publishes no
# programmatic signal for prefill support the way it does for structured outputs, so
# the rule has to be a maintained list of names. Those names carry no date and are
# pinned, so the name is itself the snapshot and is matched exactly, and a name outside
# the list is treated as accepting the prefill.
#
# Kept in its own storage rather than derived from the structured-output allowlists
# above, whose contents it currently coincides with. The two encode different
# documented boundaries: structured output starts at the 4.5 generation while prefill
# rejection starts at 4.6, so the three 4.5-generation names are structured-output
# capable and still accept a prefill. Sharing one list would hold only until a model
# moves one boundary without moving the other.
_PREFILL_UNSUPPORTED_MODELS = frozenset(
    {
        "claude-opus-4-6",
        "claude-opus-4-7",
        "claude-opus-4-8",
        "claude-opus-5",
        "claude-sonnet-4-6",
        "claude-sonnet-5",
        "claude-fable-5",
        "claude-mythos-5",
        "claude-mythos-preview",
    }
)


def _supports_json_prefill(effective_model: str | None) -> bool:
    """Whether ``effective_model`` accepts the prefilled assistant ``"{"`` message.

    See the list above for the source of truth and for why it is matched exactly and
    kept apart from the structured-output allowlists. An unrecognized name reports
    ``True``, which matches the documented rule: prefilling is the long-standing
    behaviour and only the listed names withdraw it. A rejecting model this list has
    not caught up with is therefore prefilled and answered with a 400.
    """
    return effective_model not in _PREFILL_UNSUPPORTED_MODELS


# Models that reject a non-default sampling parameter. Source of truth:
# https://platform.claude.com/docs/en/about-claude/models/migration-guide
#
# The documented rule is that setting temperature, top_p or top_k to any non-default
# value on Claude Opus 4.7 or later returns a 400, and the Claude Sonnet 5 release notes
# carry the same rule for the Sonnet line while stating it is new for Sonnet-class
# models. Sending the provider default, or omitting the parameter, stays acceptable on
# every model, so the way to honour this is to drop the parameter rather than to
# substitute a value.
#
# This is the third boundary encoded in this module and it lines up with neither of the
# others. Structured output starts at the 4.5 generation and prefill rejection at 4.6,
# while sampling rejection starts at 4.7. Claude 4.6 therefore rejects a prefill while
# still accepting a temperature, so the prefill list above cannot be reused here even
# though the two overlap.
#
# Claude Fable 5, Claude Mythos 5 and Claude Mythos Preview are listed without a
# matching sentence in the migration guide. That guide records each release's deltas,
# and these models succeed Claude Opus 4.8, which already rejects sampling parameters,
# so there was no delta to record. They are treated as rejecting because they inherit
# the constraint, not because a release note restates it.
_SAMPLING_UNSUPPORTED_MODELS = frozenset(
    {
        "claude-opus-4-7",
        "claude-opus-4-8",
        "claude-opus-5",
        "claude-sonnet-5",
        "claude-fable-5",
        "claude-mythos-5",
        "claude-mythos-preview",
    }
)

# The request parameters those models withdraw.
_SAMPLING_PARAMS = ("temperature", "top_p", "top_k")
_SAMPLING_API_VERSION = "2023-06-01"

# The (model name, parameter name) pairs already reported through the warning in
# ``chat``, so a rejected sampling parameter is surfaced once per model and parameter
# instead of on every request. The parameter belongs in the key because a model
# withdraws three of them at once: keying on the name alone would report whichever was
# dropped first and leave every later one silent.
_SAMPLING_WARNED_PARAMS: set[tuple[str, str]] = set()


def _supports_sampling_params(effective_model: str | None) -> bool:
    """Whether ``effective_model`` accepts non-default sampling parameters.

    The parameters are ``temperature``, ``top_p`` and ``top_k``. See the list above for
    the source of truth and for why it is kept apart from the prefill and
    structured-output lists. An unrecognized name reports ``True``, matching the
    documented rule: sampling parameters are the long-standing behaviour and only the
    listed names withdraw them. That default carries the same cost as
    ``_supports_json_prefill``: a rejecting model this list has not caught up with is
    sent a sampling parameter and answered with a 400.
    """
    return effective_model not in _SAMPLING_UNSUPPORTED_MODELS


def _native_output_config(output_schema: Any) -> Dict[str, Any] | None:
    """Build the Anthropic ``output_config`` for a native structured-output request.

    Returns ``None`` (leaving the request unchanged) unless the schema is a
    ``BaseModel`` subclass. A ``RowTypeInfo`` schema is skipped so it keeps the
    prompt-engineering fallback.

    Anthropic's format object carries only the schema and its type, so it shares no
    shape with the providers that nest the schema under a named, strict
    ``json_schema`` object and is built here rather than in a shared helper.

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
        "format": {
            "type": "json_schema",
            "schema": render_output_schema(model, transform_schema),
        }
    }


DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-4-6"
DEFAULT_MAX_TOKENS = 1024
DEFAULT_TEMPERATURE = 0.1
DEFAULT_JSON_PREFILL = False


def _require_non_blank(key: str, value: Any) -> None:
    if not isinstance(value, str) or not value.strip():
        msg = f"{key}: expected a non-blank string"
        raise ValueError(msg)


@stable(since=V1_0_0)
class AnthropicConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for an Anthropic chat connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.ANTHROPIC_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key", str, required=True, description="Anthropic API key."
    )
    MAX_RETRIES: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_retries",
        int,
        3,
        constraint=NumericRange.closed(0, 2**31 - 1),
        description="Maximum SDK retries after the initial request. Zero disables retries.",
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "timeout",
        float,
        60.0,
        constraint=NumericRange.at_least(0.0),
        description="Request timeout in seconds. Zero disables the timeout.",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Check the key before resource string conversion."""
        _require_non_blank("api_key", arguments.get("api_key"))
        super().__init__(arguments)


@stable(since=V1_0_0)
class AnthropicSetupConfiguration(BaseChatModelSetupConfiguration):
    """Initialization parameters for an Anthropic chat setup."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.ANTHROPIC_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model", str, DEFAULT_ANTHROPIC_MODEL, description="Anthropic model name."
    )
    MAX_TOKENS: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_tokens",
        int,
        DEFAULT_MAX_TOKENS,
        constraint=NumericRange.closed(1, 2**63 - 1),
        description="Maximum number of tokens to generate.",
    )
    TEMPERATURE: ClassVar[ResourceOption[float]] = ResourceOption(
        "temperature",
        float,
        DEFAULT_TEMPERATURE,
        constraint=NumericRange.closed(0.0, 1.0),
        description="Sampling temperature for models that support it.",
    )
    JSON_PREFILL: ClassVar[ResourceOption[bool]] = ResourceOption(
        "json_prefill",
        bool,
        DEFAULT_JSON_PREFILL,
        description="Start the assistant response with '{' on compatible requests.",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """An omitted or null model selects the setup default."""
        model = arguments.get("model")
        if model is None:
            arguments = {**arguments, "model": self.MODEL.get_default_value()}
        elif not isinstance(model, str):
            msg = "model: expected a string"
            raise ValueError(msg)
        elif not model.strip():
            msg = "Chat model setup model must not be blank."
            raise ValueError(msg)
        super().__init__(arguments)


def _validate_request_options(kwargs: Mapping[str, Any]) -> None:
    """Check explicit overrides without adding setup defaults to direct calls."""
    if "model" in kwargs:
        _require_non_blank("model", kwargs["model"])
    for option in (
        AnthropicSetupConfiguration.MAX_TOKENS,
        AnthropicSetupConfiguration.JSON_PREFILL,
    ):
        key = option.get_key()
        if key in kwargs and option.validate(kwargs[key]) is None:
            msg = f"{key} must not be null"
            raise ValueError(msg)

    body = kwargs.get("extra_body") or {}
    for key in ("model", "max_tokens", "json_prefill"):
        if key in body:
            msg = f"extra_body cannot override {key}. Pass it as a top-level chat argument."
            raise ValueError(msg)

    for source in (kwargs, body):
        if "temperature" in source:
            value = source["temperature"]
            if type(value) is int and value in (0, 1):
                value = float(value)
            if AnthropicSetupConfiguration.TEMPERATURE.validate(value) is None:
                msg = "temperature must not be null"
                raise ValueError(msg)


def _has_output_config(options: Mapping[str, Any] | None) -> bool:
    """The SDK merges extra_body into the outgoing request."""
    return options is not None and (
        "output_config" in options
        or "output_config" in (options.get("extra_body") or {})
    )


def _prepare_sampling(kwargs: Dict[str, Any]) -> None:
    """Use the sampling-compatible API only for requests that need it."""
    # SDK 2.x removed the sampling keywords. The SDK merges extra_body last.
    body = dict(kwargs.get("extra_body") or {})
    for key in _SAMPLING_PARAMS:
        if key in kwargs:
            body.setdefault(key, kwargs.pop(key))
    if not any(key in body for key in _SAMPLING_PARAMS):
        return

    # https://platform.claude.com/docs/en/api/migration-2026-10-21
    # Even older models reject sampling fields on the 2026-10-21 API.
    model = kwargs.get("model")
    headers = kwargs.get("extra_headers") or {}
    version = next(
        (value for key, value in headers.items() if key.lower() == "anthropic-version"),
        None,
    )
    if _supports_sampling_params(model) and version in (None, _SAMPLING_API_VERSION):
        if version is None:
            kwargs["extra_headers"] = {
                **headers,
                "anthropic-version": _SAMPLING_API_VERSION,
            }
    else:
        for key in _SAMPLING_PARAMS:
            if key not in body:
                continue
            dropped = body.pop(key)
            if (model, key) not in _SAMPLING_WARNED_PARAMS:
                _SAMPLING_WARNED_PARAMS.add((model, key))
                logger.warning(
                    "The request for %s does not support sampling, so the "
                    "configured %s %s was not sent.",
                    model,
                    key,
                    dropped,
                )
    if body:
        kwargs["extra_body"] = body
    else:
        kwargs.pop("extra_body", None)


class AnthropicChatModelConnection(BaseChatModelConnection):
    """Connect to Anthropic using an API key, SDK retry limit and timeout in seconds."""

    api_key: str = Field(
        description=AnthropicConnectionConfiguration.API_KEY.get_description()
    )
    max_retries: int = Field(
        default=AnthropicConnectionConfiguration.MAX_RETRIES.get_default_value(),
        description=AnthropicConnectionConfiguration.MAX_RETRIES.get_description(),
    )
    timeout: float = Field(
        default=AnthropicConnectionConfiguration.TIMEOUT.get_default_value(),
        description=AnthropicConnectionConfiguration.TIMEOUT.get_description(),
    )

    def __init__(
        self,
        api_key: str | None = None,
        max_retries: int = AnthropicConnectionConfiguration.MAX_RETRIES.get_default_value(),
        timeout: float = AnthropicConnectionConfiguration.TIMEOUT.get_default_value(),
        **kwargs: Any,
    ) -> None:
        """Initialize the Anthropic chat model connection."""
        context = kwargs.pop("resource_context", None)
        config = AnthropicConnectionConfiguration.from_arguments(
            {
                "api_key": api_key,
                "max_retries": max_retries,
                "timeout": timeout,
                **kwargs,
            }
        )
        super().__init__(resource_context=context, **config._as_arguments())

    _client: Anthropic | None = PrivateAttr(default=None)

    @property
    def client(self) -> Anthropic:
        """Get or create the Anthropic client instance."""
        if self._client is None:
            self._client = Anthropic(
                api_key=self.api_key,
                max_retries=self.max_retries,
                timeout=None if self.timeout == 0 else self.timeout,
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
        """Whether Anthropic documents structured output for ``effective_model``.

        See the module-level allowlists for the source of truth and for why a
        4.5-generation alias also matches the dated snapshot behind it while every other
        name is matched exactly. A name outside both reports ``False``. The answer
        shapes only the structured-output query; the request carries a schema it is
        handed whatever this reports.

        Reads no instance state, so capability stays answerable independently of how
        the connection was configured.
        """
        if not effective_model:
            return False
        return effective_model in _NATIVE_STRUCTURED_OUTPUT_MODELS or any(
            effective_model == prefix or effective_model.startswith(prefix + "-")
            for prefix in _NATIVE_STRUCTURED_OUTPUT_ALIAS_PREFIXES
        )

    def _can_apply_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> bool:
        """Whether a request built from these inputs would carry a derived
        ``output_config``, leaving the effective model's capability out of the answer.

        Two conditions. Only a ``BaseModel`` subclass has a native translation here,
        and only one whose schema admits no undeclared keys: a ``dict`` field admits
        them, and the derived schema closes every object, so the model could return
        only ``{}`` for one. A ``RowTypeInfo`` wrapped in ``OutputSchema``, or no
        schema at all, has none. And a caller-supplied ``output_config`` wins: it is
        the caller being explicit about the exact parameter the native branch writes,
        so the schema keeps the prompt-engineering fallback rather than the two
        competing on one request.

        The tools are not read; a bound tool does not stop this connection sending a
        schema.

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
            Read for a caller-supplied ``output_config``. These must be the parameters
            as they arrived, since a mapping the request path has already stripped
            could report a caller's value absent.

        Returns:
        -------
        bool
            ``True`` if ``output_schema`` wraps a ``BaseModel`` subclass whose schema
            admits no undeclared keys, and the caller supplied no ``output_config`` of
            its own.
        """
        model = native_output_model(output_schema)
        return (
            model is not None
            and not _has_output_config(model_kwargs)
            and not contains_open_object(model)
        )

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Direct communication with Anthropic model service for chat conversation.

        Parameters
        ----------
        messages : Sequence[ChatMessage]
            Input message sequence
        tools : Optional[List]
            List of tools that can be called by the model
        output_schema : OutputSchema | None
            The schema the response should conform to, or ``None`` for an unconstrained
            response. Native structured output is applied for a ``BaseModel`` schema
            whatever the model, unless the caller has already supplied
            ``output_config``. Any other combination sends no derived schema and keeps
            the prompt-engineering fallback.
        **kwargs : Any
            Additional parameters passed to the model service (e.g., temperature,
            max_tokens, etc.). ``json_prefill`` is consumed here rather than
            forwarded: it selects the prefilled assistant ``"{"`` message described
            below and is not a request field the provider accepts.

        Returns:
        -------
        ChatResult
            Model response message
        """
        _validate_request_options(kwargs)

        anthropic_tools = None
        if tools is not None:
            anthropic_tools = [
                to_anthropic_tool(metadata=tool.metadata) for tool in tools
            ]

        anthropic_system = convert_to_anthropic_system_prompts(messages)
        anthropic_messages = convert_to_anthropic_messages(messages)

        # Snapshotted before the pop below, so the feasibility check is asked with the
        # parameters as they arrived rather than with a mapping this path has already
        # stripped. The key the query reads is not among the stripped ones today; the
        # shape is what keeps a term added later from reading a mapping the caller's
        # value has already left.
        raw_kwargs = dict(kwargs)

        # Removed from kwargs unconditionally: it is a framework parameter, and leaving
        # it in place would reach messages.create as an unknown request field.
        json_prefill = kwargs.pop("json_prefill", False)

        # Native structured output applies only for a BaseModel schema, and only where
        # the caller supplied no output_config of its own. That value is the caller
        # being explicit about the exact parameter this branch writes, so it wins and
        # the schema keeps the prompt-engineering fallback; writing over it would drop
        # the caller's value with no error and no other trace.
        #
        # The feasibility check is shared with the structured-output query rather than
        # restated, so the branch applies whenever the query answers other than
        # INFEASIBLE. Model capability is not asked: a caller that hands this
        # connection a schema has already chosen to send it. The schema is rendered
        # only once that answer is in, because rendering raises on a schema it cannot
        # express, and rendering one this branch is about to discard would fail a
        # request the caller had already steered away from the derived config.
        if self._can_apply_native_structured_output(output_schema, tools, raw_kwargs):
            kwargs["output_config"] = _native_output_config(output_schema)

        # JSON prefill appends a prefilled assistant "{" message to steer the model
        # into emitting a JSON document. It applies only when the request carries none
        # of three features:
        #   - tool use, because the prefill forces JSON text instead of native tool_use
        #     blocks;
        #   - structured outputs, which Anthropic documents as incompatible with message
        #     prefilling - output_config already has the provider enforcing the very
        #     document the prefill exists to coax out of the model;
        #   - a model that rejects prefilling outright, which answers with a 400 rather
        #     than a completion.
        # Evaluated after the block above so the output_config test covers both ways one
        # can reach the request: derived from output_schema there, or supplied by the
        # caller. It keys on what the request ends up carrying rather than on what was
        # supplied, so a schema that could not be sent natively keeps the prefill its
        # prompt-engineering fallback depends on - unless the caller supplied an
        # output_config of its own.
        prefill_applied = (
            json_prefill is True
            and not anthropic_tools
            and not _has_output_config(kwargs)
            and _supports_json_prefill(kwargs.get("model"))
        )
        if prefill_applied:
            anthropic_messages = [
                *anthropic_messages,
                {"role": MessageRole.ASSISTANT.value, "content": "{"},
            ]

        _prepare_sampling(kwargs)
        message = self.client.messages.create(
            messages=anthropic_messages,
            tools=anthropic_tools or NOT_GIVEN,
            system=anthropic_system or NOT_GIVEN,
            **kwargs,
        )

        blocks = []
        needs_prefix = prefill_applied
        for block in message.content:
            if block.type == "text":
                text = ("{" if needs_prefix else "") + block.text
                needs_prefix = False
                blocks.append(TextBlock(text=text))
            elif block.type == "tool_use":
                blocks.append(
                    ToolCallBlock(
                        call_id=block.id or str(uuid.uuid4()),
                        name=block.name,
                        input=block.input,
                    )
                )
            elif block.type in (_THINKING, _REDACTED_THINKING):
                native = block.model_dump(mode="json")
                text = native.pop(_THINKING, None)
                blocks.append(
                    ReasoningBlock(text=text, metadata={_ANTHROPIC_METADATA: native})
                )
            else:
                msg = f"Unsupported Anthropic response block: {block.type}"
                raise ValueError(msg)
        if needs_prefix:
            blocks.insert(0, TextBlock(text="{"))
        return ChatResult(
            message=ChatMessage.assistant(blocks),
            model=kwargs.get("model"),
            response_id=message.id,
            usage=TokenUsage(
                prompt_tokens=message.usage.input_tokens,
                completion_tokens=message.usage.output_tokens,
            )
            if message.usage
            else None,
            finish_reason="length"
            if message.stop_reason == "max_tokens"
            else message.stop_reason,
        )

    @override
    def close(self) -> None:
        if self._client is not None:
            try:
                self._client.close()
            finally:
                self._client = None


class AnthropicChatModelSetup(BaseChatModelSetup):
    """The settings for Anthropic Chat Model.

    Attributes:
    ----------
    connection : str
        Name of the referenced connection. (Inherited from BaseChatModelSetup)
    model : str
        Specifies the Anthropic model to use. Defaults to ``DEFAULT_ANTHROPIC_MODEL``
        when omitted via ``__init__``. (Inherited from BaseChatModelSetup)
    prompt : Optional[Union[Prompt, str]
        Prompt template or string for the model. (Inherited from BaseChatModelSetup)
    tools : Optional[List[str]]
        List of available tools to use in the chat. (Inherited from BaseChatModelSetup)
    max_tokens: int
        The maximum number of tokens to generate before stopping. Defaults to 1024.
    temperature : float
        Amount of randomness injected into the response.
    json_prefill : bool
        When True, prefills the assistant response with "{" to enforce JSON output.
        Applies only on models Anthropic documents as accepting assistant-message
        prefilling, and is automatically disabled when tools are passed, or when the
        request carries an output_config, whether that was derived from an output
        schema or supplied by the caller. Defaults to False.
    """

    _setup_configuration: ClassVar[type[AnthropicSetupConfiguration]] = (
        AnthropicSetupConfiguration
    )

    max_tokens: int = Field(
        default=AnthropicSetupConfiguration.MAX_TOKENS.get_default_value(),
        description=AnthropicSetupConfiguration.MAX_TOKENS.get_description(),
    )
    temperature: float = Field(
        default=AnthropicSetupConfiguration.TEMPERATURE.get_default_value(),
        description=AnthropicSetupConfiguration.TEMPERATURE.get_description(),
    )
    json_prefill: bool = Field(
        default=AnthropicSetupConfiguration.JSON_PREFILL.get_default_value(),
        description=AnthropicSetupConfiguration.JSON_PREFILL.get_description(),
    )

    def __init__(
        self,
        connection: str,
        model: str | None = DEFAULT_ANTHROPIC_MODEL,
        max_tokens: int = DEFAULT_MAX_TOKENS,
        temperature: float = DEFAULT_TEMPERATURE,
        *,
        json_prefill: bool = DEFAULT_JSON_PREFILL,
        **kwargs: Any,
    ) -> None:
        """Init method."""
        super().__init__(
            connection=connection,
            model=model,
            max_tokens=max_tokens,
            temperature=temperature,
            json_prefill=json_prefill,
            **kwargs,
        )

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Get model-specific keyword arguments."""
        return {
            "model": self.model,
            "max_tokens": self.max_tokens,
            "temperature": self.temperature,
            "json_prefill": self.json_prefill,
        }
