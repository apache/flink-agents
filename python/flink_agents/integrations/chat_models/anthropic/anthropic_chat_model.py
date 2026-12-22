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
import re
import uuid
from types import MappingProxyType
from typing import Annotated, Any, ClassVar, Dict, List, Mapping, Sequence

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
    _without_tool_only_params,
)
from flink_agents.api.chat_result import ChatResult, TokenUsage
from flink_agents.api.configuration import AllowedValues, NonBlank, NumericRange
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental, stable
from flink_agents.api.tools.tool import Tool, ToolMetadata

_ANTHROPIC_METADATA = "anthropic"
_THINKING = "thinking"
_REDACTED_THINKING = "redacted_thinking"
_IMAGE_MEDIA_TYPES = frozenset({"image/jpeg", "image/png", "image/gif", "image/webp"})


def to_anthropic_tool(
    *, metadata: ToolMetadata, skip_length_check: bool = False, strict: bool = False
) -> ToolParam:
    """Convert to Anthropic tool: https://docs.anthropic.com/en/api/messages#body-tools."""
    if not skip_length_check and len(metadata.description) > 1024:
        msg = (
            "Tool description exceeds maximum length of 1024 characters. "
            "Please shorten your description or move it to the prompt."
        )
        raise ValueError(msg)
    tool: ToolParam = {
        "name": metadata.name,
        "description": metadata.description,
        "input_schema": metadata.get_parameters_dict(),
    }
    if strict:
        tool["strict"] = True
    return tool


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


DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-4-6"
DEFAULT_MAX_TOKENS = 1024
_EMPTY_KWARGS: Mapping[str, Any] = MappingProxyType({})


@stable(since=V1_0_0)
class AnthropicConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for an Anthropic chat connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.ANTHROPIC_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key",
        str,
        required=True,
        constraint=NonBlank(),
        description="Anthropic API key.",
    )
    BASE_URL: Annotated[ResourceOption[str], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "base_url",
            str,
            constraint=NonBlank(),
            description="Optional base URL for the Anthropic client.",
        )
    )
    DEFAULT_HEADERS: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "default_headers",
            dict,
            description="HTTP headers sent with every Anthropic request.",
        )
    )
    DEFAULT_QUERY: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "default_query",
            dict,
            description="URL query parameters sent with every Anthropic request.",
        )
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
        """Validate connection arguments and HTTP headers."""
        _validate_headers("default_headers", arguments.get("default_headers"))
        _validate_query("default_query", arguments.get("default_query"))
        super().__init__(arguments)


@stable(since=V1_0_0)
class AnthropicSetupConfiguration(BaseChatModelSetupConfiguration):
    """Initialization parameters for an Anthropic chat setup."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.ANTHROPIC_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        DEFAULT_ANTHROPIC_MODEL,
        constraint=NonBlank(),
        description="Anthropic model name.",
    )
    MAX_TOKENS: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_tokens",
        int,
        DEFAULT_MAX_TOKENS,
        constraint=NumericRange.closed(1, 2**63 - 1),
        description="Maximum number of tokens to generate.",
    )
    EFFORT: Annotated[ResourceOption[str], Experimental(since=V1_0_0)] = ResourceOption(
        "effort",
        str,
        constraint=AllowedValues(["low", "medium", "high", "xhigh", "max"]),
        description="Reasoning effort in output_config. Omit to use the model default.",
    )
    STOP_SEQUENCES: Annotated[ResourceOption[list], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "stop_sequences", list, description="Strings that stop generation."
        )
    )
    STRICT_TOOLS: Annotated[ResourceOption[bool], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "strict_tools",
            bool,
            False,
            description="Enforce the input schema for each tool.",
        )
    )

    EXTRA_HEADERS: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "extra_headers",
            dict,
            description="HTTP headers overriding matching connection defaults.",
        )
    )
    EXTRA_QUERY: Annotated[ResourceOption[dict], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "extra_query",
            dict,
            description="URL query parameters overriding matching connection defaults.",
        )
    )
    TIMEOUT: Annotated[ResourceOption[float], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "timeout",
            float,
            constraint=NumericRange.at_least(0.0),
            description="Override the connection timeout in seconds. Zero disables timeouts.",
        )
    )

    OPTIONS = (
        "model",
        "max_tokens",
        "effort",
        "stop_sequences",
        "strict_tools",
        "extra_headers",
        "extra_query",
        "timeout",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate the effective Anthropic request options."""
        super().__init__(arguments)
        _validate_headers("extra_headers", self.get(self.EXTRA_HEADERS))
        _validate_query("extra_query", self.get(self.EXTRA_QUERY))
        _validate_stops(self.get(self.STOP_SEQUENCES))
        _validate_body(self.get(self.ADDITIONAL_KWARGS))

    @classmethod
    def parse_parameters(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Validate per-call overrides, including stop sequences and body fields."""
        overrides = super().parse_parameters(arguments)
        _validate_headers("extra_headers", overrides.get("extra_headers"))
        _validate_query("extra_query", overrides.get("extra_query"))
        _validate_stops(overrides.get("stop_sequences"))
        _validate_body(overrides)
        return overrides


def _validate_stops(stops: Any) -> None:
    if stops is None:
        return
    if not isinstance(stops, list) or any(
        not isinstance(value, str) for value in stops
    ):
        msg = "stop_sequences: expected a list of strings"
        raise ValueError(msg)


def _require_string_keys(key: str, value: Any) -> None:
    if not isinstance(value, Mapping) or any(not isinstance(k, str) for k in value):
        msg = f"{key}: expected a mapping with string keys"
        raise ValueError(msg)


def _validate_query(key: str, query: Any) -> None:
    if query is None:
        return
    _require_string_keys(key, query)
    if any(not isinstance(value, str) for value in query.values()):
        msg = f"{key}: expected string values"
        raise ValueError(msg)


def _validate_headers(key: str, headers: Any) -> None:
    if headers is None:
        return
    _require_string_keys(key, headers)
    seen = set()
    for name, value in headers.items():
        if not re.fullmatch(r"[A-Za-z0-9!#$%&'*+.^_`|~-]+", name):
            msg = f"{key}: invalid HTTP header name"
            raise ValueError(msg)
        if name.lower() in seen:
            msg = f"{key}: duplicate HTTP header name"
            raise ValueError(msg)
        seen.add(name.lower())
        if not isinstance(value, str) or "\r" in value or "\n" in value:
            msg = f"{key}: expected string values without line breaks"
            raise ValueError(msg)


def _validate_body(body: Mapping[str, Any]) -> None:
    for key in ("system", "json_prefill"):
        if key in body:
            msg = f"Unsupported Anthropic parameter: {key}"
            raise ValueError(msg)
    if "output_config" in body:
        _require_string_keys("output_config", body["output_config"])


def _has_output_format(options: Mapping[str, Any] | None) -> bool:
    """Only an explicit format conflicts with a derived schema."""
    if options is None:
        return False
    for source in (options, options.get("extra_body")):
        if isinstance(source, Mapping):
            config = source.get("output_config")
            if isinstance(config, Mapping) and "format" in config:
                return True
    return False


_SDK_REQUEST_KEYS = (
    "model",
    "max_tokens",
    "strict_tools",
    "extra_headers",
    "extra_query",
    "timeout",
)


def _request_options(options: Mapping[str, Any]) -> Dict[str, Any]:
    """Prepare a fresh set of SDK arguments, preserving the caller's nested maps."""
    kwargs = dict(options)
    if kwargs.get("model") is None:
        msg = "model is required for Anthropic Messages"
        raise ValueError(msg)
    body = kwargs.pop("extra_body", None)
    if body is not None:
        _require_string_keys("extra_body", body)
        _validate_body(body)
        if "effort" in body and "effort" not in kwargs:
            AnthropicSetupConfiguration.EFFORT.validate(body["effort"])
        if "stop_sequences" in body and "stop_sequences" not in kwargs:
            _validate_stops(body["stop_sequences"])
        for key in ("model", "max_tokens", "strict_tools", "messages", "tools"):
            if key in body:
                msg = f"extra_body cannot override {key}"
                raise ValueError(msg)
    extras = dict(body or {})

    # Send a single output_config so the SDK cannot overwrite a derived format.
    output = {**kwargs.pop("output_config", {}), **extras.pop("output_config", {})}
    effort = kwargs.pop("effort", extras.pop("effort", None))
    if effort is not None:
        output["effort"] = effort
    stops = kwargs.pop("stop_sequences", extras.pop("stop_sequences", None))

    # Keep SDK controls separate from arbitrary Messages API body fields.
    request = {key: kwargs.pop(key) for key in _SDK_REQUEST_KEYS if key in kwargs}
    # Omit cleared HTTP options so the SDK inherits client defaults. The SDK
    # interprets an explicit timeout of None as disabling the timeout.
    for key in ("extra_headers", "extra_query", "timeout"):
        if request.get(key) is None:
            request.pop(key, None)
    if request.get("timeout") == 0:
        request["timeout"] = None
    if output:
        request["output_config"] = output
    if stops is not None:
        request["stop_sequences"] = stops
    if kwargs or extras:
        request["extra_body"] = {**kwargs, **extras}
    return request


class AnthropicChatModelConnection(BaseChatModelConnection):
    """Connect to Anthropic using an API key, SDK retry limit and timeout in seconds."""

    api_key: str = Field(
        description=AnthropicConnectionConfiguration.API_KEY.get_description()
    )
    base_url: str | None = Field(
        default=None,
        description=AnthropicConnectionConfiguration.BASE_URL.get_description(),
    )
    default_headers: Dict[str, str] | None = Field(
        default=None,
        description=AnthropicConnectionConfiguration.DEFAULT_HEADERS.get_description(),
        repr=False,
    )
    default_query: Dict[str, str] | None = Field(
        default=None,
        description=AnthropicConnectionConfiguration.DEFAULT_QUERY.get_description(),
        repr=False,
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
        *,
        base_url: str | None = None,
        default_headers: Mapping[str, str] | None = None,
        default_query: Mapping[str, str] | None = None,
        **kwargs: Any,
    ) -> None:
        """Initialize the Anthropic chat model connection."""
        context = kwargs.pop("resource_context", None)
        config = AnthropicConnectionConfiguration.from_arguments(
            {
                "api_key": api_key,
                "base_url": base_url,
                "default_headers": default_headers,
                "default_query": default_query,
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
                base_url=self.base_url,
                default_headers=self.default_headers,
                default_query=self.default_query,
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
        """A closed model can supply a format unless the request already has one.

        The capability query and the request builder check the same inputs. An
        effort setting shares the output_config object with the generated format.
        """
        model = native_output_model(output_schema)
        return (
            model is not None
            and not _has_output_format(model_kwargs)
            and not contains_open_object(model)
        )

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Send a Messages request with any requested tools and native output format."""
        request = _request_options(kwargs)
        strict = request.pop("strict_tools", False)
        anthropic_tools = [
            to_anthropic_tool(metadata=tool.metadata, strict=strict)
            for tool in tools or []
        ]
        anthropic_system = convert_to_anthropic_system_prompts(messages)
        anthropic_messages = convert_to_anthropic_messages(messages)
        if self._can_apply_native_structured_output(output_schema, tools, kwargs):
            request.setdefault("output_config", {})["format"] = {
                "type": "json_schema",
                "schema": render_output_schema(
                    native_output_model(output_schema), transform_schema
                ),
            }

        message = self.client.messages.create(
            messages=anthropic_messages,
            tools=anthropic_tools or NOT_GIVEN,
            system=anthropic_system or NOT_GIVEN,
            **request,
        )

        blocks = []
        for block in message.content:
            if block.type == "text":
                blocks.append(TextBlock(text=block.text))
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
    """Anthropic Messages options and shared chat model settings."""

    _setup_configuration: ClassVar[type[AnthropicSetupConfiguration]] = (
        AnthropicSetupConfiguration
    )

    max_tokens: int = Field(
        default=AnthropicSetupConfiguration.MAX_TOKENS.get_default_value(),
        description=AnthropicSetupConfiguration.MAX_TOKENS.get_description(),
    )
    effort: str | None = Field(
        default=None, description=AnthropicSetupConfiguration.EFFORT.get_description()
    )
    stop_sequences: List[str] | None = Field(
        default=None,
        description=AnthropicSetupConfiguration.STOP_SEQUENCES.get_description(),
    )
    strict_tools: bool = Field(
        default=AnthropicSetupConfiguration.STRICT_TOOLS.get_default_value(),
        description=AnthropicSetupConfiguration.STRICT_TOOLS.get_description(),
    )

    extra_headers: Dict[str, str] | None = Field(
        default=None,
        description=AnthropicSetupConfiguration.EXTRA_HEADERS.get_description(),
        repr=False,
    )
    extra_query: Dict[str, str] | None = Field(
        default=None,
        description=AnthropicSetupConfiguration.EXTRA_QUERY.get_description(),
        repr=False,
    )
    timeout: float | None = Field(
        default=None,
        description=AnthropicSetupConfiguration.TIMEOUT.get_description(),
    )

    def __init__(
        self,
        connection: str,
        model: str | None = DEFAULT_ANTHROPIC_MODEL,
        max_tokens: int = DEFAULT_MAX_TOKENS,
        *,
        effort: str | None = None,
        stop_sequences: List[str] | None = None,
        strict_tools: bool = AnthropicSetupConfiguration.STRICT_TOOLS.get_default_value(),
        extra_headers: Mapping[str, str] | None = None,
        extra_query: Mapping[str, str] | None = None,
        timeout: float | None = None,
        additional_kwargs: Mapping[str, Any] = _EMPTY_KWARGS,
        **kwargs: Any,
    ) -> None:
        """Initialize the setup from the declared model and common options."""
        super().__init__(
            connection=connection,
            model=model,
            max_tokens=max_tokens,
            effort=effort,
            stop_sequences=stop_sequences,
            strict_tools=strict_tools,
            extra_headers=extra_headers,
            extra_query=extra_query,
            timeout=timeout,
            additional_kwargs=additional_kwargs,
            **kwargs,
        )

    @override
    def _request_parameters(
        self, overrides: Mapping[str, Any], *, has_tools: bool
    ) -> Dict[str, Any]:
        params = super()._request_parameters(overrides, has_tools=has_tools)
        body = params.get("extra_body")
        if not isinstance(body, Mapping):
            return params

        # The SDK merges extra_body last. A setup default there must not mask a
        # flat call override. Explicit call-level extra_body keeps its precedence.
        if overrides and "extra_body" not in overrides:
            body = {
                key: value
                for key, value in body.items()
                if key not in overrides
                or key in _SDK_REQUEST_KEYS
                or key in ("output_config", "effort", "stop_sequences")
            }
        params["extra_body"] = body if has_tools else _without_tool_only_params(body)
        return params
