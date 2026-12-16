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
import json
import uuid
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
from urllib.parse import urlsplit

from dashscope.types.completions import ChatCompletion, ChatCompletionMessage
from pydantic import Field
from typing_extensions import override

from flink_agents.api.agents.types import (
    OutputSchema,
    native_output_model,
    render_output_schema,
)
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import (
    AudioBlock,
    Base64Source,
    ChatMessage,
    ImageBlock,
    MediaBlock,
    MessageRole,
    ReasoningBlock,
    TextBlock,
    ToolCallBlock,
    UnsupportedContentBlockError,
    VideoBlock,
)
from flink_agents.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
    NativeStructuredOutputSupport,
)
from flink_agents.api.chat_result import ChatResult, TokenUsage
from flink_agents.api.configuration import AllowedValues, NumericRange
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental, stable
from flink_agents.api.tools.tool import Tool, ToolMetadata
from flink_agents.integrations.dashscope_utils import (
    DEFAULT_MAX_RETRIES,
    DashScopeClientMixin,
    DashScopeTimeout,
    dashscope_request_errors,
    split_request_options,
    usage_counters,
)

DEFAULT_TIMEOUT = 60.0
DEFAULT_MODEL = "qwen-plus"
_UNSET = object()
_DashScopeApiType = Literal["auto", "text", "multimodal"]
_DEFAULT_API_TYPE: _DashScopeApiType = "auto"
_DashScopeTask = Literal["asr", "image_generation"]

# JSON Schema capability is checked against the selected interface. Snapshots in
# the same family can use different interfaces, so names are matched exactly.
# https://help.aliyun.com/zh/model-studio/qwen-structured-output
# https://help.aliyun.com/zh/model-studio/text-generation
_NATIVE_STRUCTURED_OUTPUT_MODELS = {
    "text": frozenset(
        {
            "qwen3.7-max",
            "qwen3.7-max-preview",
            "qwen3.7-max-2026-05-17",
            "qwen3.7-max-2026-05-20",
        }
    ),
    "multimodal": frozenset(
        {
            "qwen3.7-plus",
            "qwen3.7-plus-2026-05-26",
            "qwen3.7-flash",
            "qwen3.7-flash-2026-07-15",
            "qwen3.7-max-2026-06-08",
            "qwen3.8-max",
            "qwen3.8-max-0902",
            "qwen3.8-flash",
        }
    ),
}
# Match a family name or its hyphenated variants. Keep chat families specific:
# embedding, rerank, OCR and realtime models have different request contracts.
# https://help.aliyun.com/zh/model-studio/vision
# https://help.aliyun.com/zh/model-studio/text-generation
# https://help.aliyun.com/zh/model-studio/web-search
_MULTIMODAL_MODEL_FAMILIES = (
    "qwen-vl-plus",
    "qwen-vl-max",
    "qwen3-vl-plus",
    "qwen3-vl-flash",
    "qwen3.5-plus",
    "qwen3.5-flash",
    "qwen3.6-plus",
    "qwen3.6-flash",
    "qwen3.7-plus",
    "qwen3.7-flash",
    "qwen3.8-max",
    "qwen3.8-flash",
    "qvq",
)
# Size-based chat names start with a parameter size after these prefixes,
# e.g. qwen3-vl-8b-instruct or qwen3.8-2.4t-a95b. Requiring a leading digit
# avoids classifying qwen3-vl-embedding or qwen3.6-max-preview as MMC chat.
_MULTIMODAL_MODEL_SIZE_PREFIXES = (
    "qwen2-vl-",
    "qwen2.5-vl-",
    "qwen3-vl-",
    "qwen3.5-",
    "qwen3.6-",
    "qwen3.8-",
)
# The older Qwen3.7-Max snapshots use text generation; only this snapshot uses
# MMC. Kimi uses an exact name rather than assuming every Kimi model uses MMC.
# https://help.aliyun.com/en/model-studio/kimi-api
_MULTIMODAL_MODELS = frozenset({"qwen3.7-max-2026-06-08", "kimi-k2.5"})
_ASR_FORMAT_ALIASES = {
    "audio/mpeg": "mp3",
    "audio/x-ms-wma": "wma",
    "video/quicktime": "mov",
    "video/x-matroska": "mkv",
    "video/x-msvideo": "avi",
    "video/x-ms-wmv": "wmv",
}


def _resolve_api_type(
    api_type: str, model: str | None, *, task: _DashScopeTask | None = None
) -> str:
    """Resolve the interface for the task or chat model."""
    if api_type not in get_args(_DashScopeApiType):
        msg = (
            f"Invalid DashScope api_type {api_type!r}; "
            "expected 'auto', 'text', or 'multimodal'."
        )
        raise ValueError(msg)
    if task is not None:
        return "multimodal"
    if api_type != "auto":
        return api_type
    if not isinstance(model, str):
        return "text"
    if (
        model in _MULTIMODAL_MODELS
        or any(
            model == family or model.startswith(f"{family}-")
            for family in _MULTIMODAL_MODEL_FAMILIES
        )
        or any(
            model.startswith(prefix) and model.removeprefix(prefix)[:1].isdigit()
            for prefix in _MULTIMODAL_MODEL_SIZE_PREFIXES
        )
    ):
        return "multimodal"
    return "text"


def _validate_asr_request(
    messages: Sequence[ChatMessage],
    tools: List[Tool] | None,
    output_schema: OutputSchema | None,
    response_format: Any,
) -> AudioBlock:
    """Return the single recording in a transcription request."""
    if tools or output_schema is not None or response_format is not None:
        msg = (
            "DashScope ASR only transcribes audio; tools, output_schema and "
            "response_format are not supported. Use a text model to process "
            "the transcription afterward."
        )
        raise ValueError(msg)
    if (
        len(messages) != 1
        or messages[0].role != MessageRole.USER
        or len(messages[0].blocks) != 1
        or not isinstance(messages[0].blocks[0], AudioBlock)
    ):
        msg = (
            "DashScope ASR requires one user message containing exactly one AudioBlock."
        )
        raise ValueError(msg)
    return messages[0].blocks[0]


def _validate_image_generation_request(
    messages: Sequence[ChatMessage],
    tools: List[Tool] | None,
    output_schema: OutputSchema | None,
    response_format: Any,
) -> None:
    """Require a single user prompt with optional reference images."""
    if tools or output_schema is not None or response_format is not None:
        msg = (
            "DashScope image generation and editing do not support tools, "
            "output_schema or response_format."
        )
        raise ValueError(msg)
    if len(messages) != 1 or messages[0].role != MessageRole.USER:
        msg = "DashScope image generation and editing require one user message."
        raise ValueError(msg)

    blocks = messages[0].blocks
    prompts = [block for block in blocks if isinstance(block, TextBlock)]
    if (
        len(prompts) != 1
        or not prompts[0].text.strip()
        or any(not isinstance(block, TextBlock | ImageBlock) for block in blocks)
    ):
        msg = (
            "DashScope image generation and editing require one non-empty text "
            "prompt and optional image blocks."
        )
        raise ValueError(msg)


def _is_empty_text_part(part: object) -> bool:
    # The native SDK keeps explicit empty text in content_parts alongside media.
    return part in ({"text": ""}, {"type": "text", "text": ""})


def _generated_image_blocks(message: ChatCompletionMessage) -> list[ImageBlock]:
    """Decode the ordered PNG URLs returned by the synchronous image models."""
    msg = (
        "DashScope image generation must return a non-empty list of HTTP(S) image URLs."
    )
    if message.content:
        raise RuntimeError(msg)
    blocks = []
    for part in message.content_parts or []:
        if _is_empty_text_part(part):
            continue
        source = part.get("image") if isinstance(part, dict) else None
        if not isinstance(source, str) or not source:
            raise RuntimeError(msg)
        url = urlsplit(source)
        if url.scheme not in {"http", "https"} or not url.netloc:
            raise RuntimeError(msg)
        blocks.append(ImageBlock.from_url("image/png", source))
    if not blocks:
        raise RuntimeError(msg)
    return blocks


def _chat_result(
    completion: ChatCompletion,
    *,
    model: str | None,
    task: _DashScopeTask | None,
    api_type: str,
    extract_reasoning: bool,
) -> ChatResult:
    """Convert a typed DashScope completion to the result of the requested task."""
    is_asr = task == "asr"
    if not completion.choices:
        msg = (
            "DashScope ASR response did not contain a transcript."
            if is_asr
            else "DashScope chat response did not contain any choices."
        )
        raise RuntimeError(msg)
    choice = completion.choices[0]
    message = choice.message
    blocks = []
    if extract_reasoning and message.reasoning_content:
        blocks.append(ReasoningBlock(text=message.reasoning_content))
    if task == "image_generation":
        blocks.extend(_generated_image_blocks(message))
    else:
        parts = message.content_parts or []
        if api_type == "multimodal" and any(
            not _is_empty_text_part(part) for part in parts
        ):
            msg = "DashScope multimodal chat only supports text response content."
            if is_asr:
                msg = "DashScope ASR requires a text-only transcript."
            raise RuntimeError(msg)
        if is_asr and message.content is None and not parts:
            msg = "DashScope ASR response did not contain a transcript."
            raise RuntimeError(msg)
        if message.content or parts or is_asr:
            blocks.append(TextBlock(text=message.content or ""))
    for call in message.tool_calls or []:
        try:
            arguments = json.loads(call.function.arguments)
        except json.JSONDecodeError as exc:
            msg = f"DashScope tool {call.function.name!r} returned invalid JSON arguments."
            raise ValueError(msg) from exc
        if not isinstance(arguments, dict):
            msg = f"DashScope tool {call.function.name!r} arguments must be a JSON object."
            raise ValueError(msg)  # noqa: TRY004 - invalid JSON argument value
        blocks.append(
            ToolCallBlock(
                call_id=call.id or str(uuid.uuid4()),
                name=call.function.name,
                input=arguments,
            )
        )
    counts = usage_counters(completion.usage)
    token_usage = None
    if "input_tokens" in counts or "output_tokens" in counts:
        token_usage = TokenUsage(
            prompt_tokens=counts.get("input_tokens"),
            completion_tokens=counts.get("output_tokens"),
        )
    return ChatResult(
        message=ChatMessage.assistant(blocks),
        model=model,
        usage=token_usage,
        finish_reason=choice.finish_reason,
    )


def _native_response_format(
    output_schema: OutputSchema | None,
) -> Dict[str, Any] | None:
    """Build the DashScope ``response_format`` for a native structured-output request.

    Returns ``None`` (leaving behavior unchanged) unless the schema is a ``BaseModel``
    subclass. A ``RowTypeInfo`` schema is skipped so it keeps the prompt-engineering
    fallback.

    Raises ``TypeError`` if a ``BaseModel`` schema cannot be rendered, naming the
    schema class rather than letting Pydantic's own error, which names only its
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
            "strict": True,
            "schema": render_output_schema(model, lambda m: m.model_json_schema()),
        },
    }


def to_dashscope_tool(
    metadata: ToolMetadata,
    skip_length_check: bool = False,  # noqa:FBT001
) -> Dict[str, Any]:
    """To DashScope tool."""
    if not skip_length_check and len(metadata.description) > 1024:
        msg = (
            "Tool description exceeds maximum length of 1024 characters. "
            "Please shorten your description or move it to the prompt."
        )
        raise ValueError(msg)
    return {
        "type": "function",
        "function": {
            "name": metadata.name,
            "description": metadata.description,
            "parameters": metadata.get_parameters_dict(),
        },
    }


@stable(since=V1_0_0)
class DashScopeConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for the DashScope chat connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.DASHSCOPE_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key", str, description="DashScope API key. Defaults to DASHSCOPE_API_KEY."
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "timeout",
        float,
        DEFAULT_TIMEOUT,
        constraint=NumericRange.greater_than(0.0),
        description="HTTP request timeout in seconds.",
    )
    MAX_RETRIES: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_retries",
        int,
        DEFAULT_MAX_RETRIES,
        constraint=NumericRange.at_least(0),
        description="Maximum SDK retries per request.",
    )
    REGION: ClassVar[ResourceOption[str]] = ResourceOption(
        "region", str, description="DashScope gateway region."
    )
    WORKSPACE: ClassVar[ResourceOption[str]] = ResourceOption(
        "workspace", str, description="Bailian workspace ID."
    )
    BASE_URL: ClassVar[ResourceOption[str]] = ResourceOption(
        "base_url", str, description="Custom HTTP API root overriding the gateway URL."
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Keep non-string credentials and gateway settings out of the SDK."""
        for option in (self.API_KEY, self.REGION, self.WORKSPACE, self.BASE_URL):
            key = option.get_key()
            value = arguments.get(key)
            if value is not None and not isinstance(value, str):
                msg = f"{key}: expected a string"
                raise ValueError(msg)
        super().__init__(arguments)


class DashScopeChatModelConnection(DashScopeClientMixin, BaseChatModelConnection):
    """Manage the connection to the DashScope API server.

    Direct callers can issue requests immediately and should call ``close()``
    after the last request. The FA runtime manages registered connections.

    Attributes:
    ----------
    api_key : str
        Your DashScope API key.
    timeout : float
        The timeout for making http request to DashScope API server.
    max_retries : int
        Maximum SDK retries per request. Defaults to zero.
    """

    timeout: DashScopeTimeout = DEFAULT_TIMEOUT

    def __init__(
        self,
        api_key: str | None = None,
        timeout: float = DEFAULT_TIMEOUT,
        max_retries: int = DEFAULT_MAX_RETRIES,
        **kwargs: Any,
    ) -> None:
        """Create a connection with the configured timeout and SDK retry limit."""
        context = kwargs.pop("resource_context", None)
        config = DashScopeConnectionConfiguration.from_arguments(
            {
                "api_key": api_key,
                "timeout": timeout,
                "max_retries": max_retries,
                **kwargs,
            }
        )
        super().__init__(resource_context=context, **config._as_arguments())

    @override
    def supports_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> NativeStructuredOutputSupport:
        """``INFEASIBLE`` exactly when ``chat`` skips its native branch.

        Feasibility is the helper the native branch asks; capability only separates
        ``FEASIBLE`` from ``NATIVE_RECOMMENDED``, judged on the effective model and
        the selected interface. An omitted interface uses text generation.
        """
        if not self._can_apply_native_structured_output(
            output_schema, tools, model_kwargs
        ):
            return NativeStructuredOutputSupport.INFEASIBLE
        model = self._effective_model_for(model_kwargs)
        api_type = _resolve_api_type(
            (model_kwargs or {}).get("api_type", _DEFAULT_API_TYPE), model
        )
        if self._model_supports_native_structured_output(model, api_type):
            return NativeStructuredOutputSupport.NATIVE_RECOMMENDED
        return NativeStructuredOutputSupport.FEASIBLE

    def _model_supports_native_structured_output(
        self, effective_model: str | None, api_type: str
    ) -> bool:
        """Whether the model supports JSON Schema on the resolved interface.

        An unlisted model/interface pair is not recommended for native output.
        This recommendation does not prevent a caller from sending a native schema.

        Args:
            effective_model: The model the request will be issued against, may be
                ``None``.
            api_type: The resolved interface, ``text`` or ``multimodal``.

        Returns:
            Whether native JSON Schema is recommended for this model/interface pair.
        """
        return effective_model in _NATIVE_STRUCTURED_OUTPUT_MODELS[api_type]

    def _effective_model_for(
        self, model_kwargs: Mapping[str, Any] | None
    ) -> str | None:
        """Return the model specified in the request parameters."""
        return None if model_kwargs is None else model_kwargs.get("model")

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
        prompt-engineering fallback.

        A caller-supplied ``response_format`` is deliberately not a condition: the
        branch answers that conflict by raising rather than by skipping, so a caller
        that asked here first can still be met with an exception. Reporting the
        conflict infeasible instead would turn a documented error into a silently
        unconstrained request. Rendering raises likewise, on a ``BaseModel`` that
        carries no JSON Schema, so a ``True`` is not a promise the call succeeds.

        The ASR and image generation tasks bypass native schema rendering.
        For chat, bound tools can accompany a native schema.

        Parameters
        ----------
        output_schema : OutputSchema | None
            The schema the request would carry, or ``None`` for an unconstrained
            request.
        tools : List[Tool] | None
            Not read; bound tools do not stop this connection sending a native schema.
        model_kwargs : Mapping[str, Any] | None
            Used to determine the task.

        Returns:
        -------
        bool
            ``True`` if the task is chat and the schema wraps a ``BaseModel`` subclass.
        """
        return (model_kwargs or {}).get("task") is None and native_output_model(
            output_schema
        ) is not None

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Process a sequence of messages, and return a response.

        Parameters
        ----------
        messages : Sequence[ChatMessage]
            Input message sequence
        tools : Optional[List]
            List of tools that can be called by the model
        output_schema : OutputSchema | None
            The schema the response should conform to, or ``None`` for an
            unconstrained response. Native structured output is applied for a
            ``BaseModel`` schema whatever the model; a ``RowTypeInfo`` schema keeps the
            prompt-engineering fallback. A ``response_format`` supplied alongside a
            schema is refused rather than resolved. ASR, image generation and image
            editing requests reject output schemas.
        **kwargs : Any
            ``api_type`` defaults to ``auto``, which selects ``multimodal`` for
            recognized multimodal model names and ``text`` otherwise.
            Both interfaces accept text messages and tool calls. The multimodal
            interface accepts user images and video files from HTTP(S)
            URLs or Base64 sources. Set ``task="asr"`` with a Qwen-Audio-ASR model
            to transcribe one user AudioBlock. The audio format is inferred from the
            media type unless ``format`` is supplied. ASR does not accept tools or
            structured output.
            Set ``task="image_generation"`` with a Qwen-Image model to generate
            or edit images. This task accepts a single user prompt
            with optional image blocks and returns images. It does not accept
            tools or structured output. Media inputs in assistant or tool messages
            are unsupported. Chat returns one non-streaming response.
            Additional model parameters are passed to the model service.

        Returns:
        -------
        ChatResult
            Model response message.
        """
        # Check native schema feasibility against the original request arguments.
        raw_kwargs = dict(kwargs)

        extract_reasoning = bool(kwargs.pop("extract_reasoning", False))

        task = kwargs.pop("task", None)
        if task is not None and task not in get_args(_DashScopeTask):
            msg = (
                f"Invalid DashScope task {task!r}; "
                "expected 'asr', 'image_generation', or None."
            )
            raise ValueError(msg)
        model_name = kwargs.pop("model", None)
        if not isinstance(model_name, str) or not model_name.strip():
            msg = "'model' must be a non-blank string."
            raise ValueError(msg)
        api_type = _resolve_api_type(
            kwargs.pop("api_type", _DEFAULT_API_TYPE), model_name, task=task
        )
        if task == "asr":
            audio = _validate_asr_request(
                messages, tools, output_schema, kwargs.get("response_format")
            )
            if kwargs.get("format") is None:
                media_type = audio.media_type.partition(";")[0].strip().lower()
                subtype = media_type.rpartition("/")[2].removeprefix("x-")
                kwargs["format"] = _ASR_FORMAT_ALIASES.get(media_type, subtype)
        elif task == "image_generation":
            _validate_image_generation_request(
                messages, tools, output_schema, kwargs.get("response_format")
            )

        dashscope_tools: List[Dict[str, Any]] | None = (
            [to_dashscope_tool(tool.metadata) for tool in tools] if tools else None
        )
        dashscope_messages = self.__convert_to_dashscope_messages(
            messages, api_type, task=task
        )

        # The feasibility check is shared with the structured-output query rather than
        # restated, so the branch applies whenever the query answers other than
        # INFEASIBLE. Model capability is not asked: a caller that hands this
        # connection a schema has already chosen to send it. A payload with no native
        # translation is reported infeasible there, so it never reaches the conflict
        # test below and cannot raise over a response_format this branch was never
        # going to write.
        if self._can_apply_native_structured_output(output_schema, tools, raw_kwargs):
            # Tested before the schema is rendered, because a caller who supplies both
            # a schema and a response_format has a conflict to resolve whatever the
            # schema turns out to render to, and reporting a render failure instead
            # would describe the wrong problem. The name is read off the model class,
            # so this needs no rendered document.
            native_model = native_output_model(output_schema)
            if "response_format" in kwargs:
                msg = (
                    f"The {native_model.__name__} output schema is sent as "
                    f"response_format to model '{model_name}', so response_format "
                    f"must not also be passed as a kwarg. Remove that value, or "
                    f"omit output_schema to set response_format directly."
                )
                raise ValueError(msg)
            kwargs["response_format"] = _native_response_format(output_schema)

        completion = self._request_completion(
            model_name, dashscope_messages, api_type, task, dashscope_tools, kwargs
        )
        return _chat_result(
            completion,
            model=str(model_name) if model_name is not None else None,
            task=task,
            api_type=api_type,
            extract_reasoning=extract_reasoning,
        )

    def _request_completion(
        self,
        model: str,
        messages: list[dict[str, Any]],
        api_type: str,
        task: _DashScopeTask | None,
        tools: list[dict[str, Any]] | None,
        kwargs: dict[str, Any],
    ) -> ChatCompletion:
        options = split_request_options(kwargs, default_timeout=self.timeout)
        client = self._get_client()
        resource = (
            client.multimodal.chat
            if api_type == "multimodal"
            else client.chat.completions
        )
        if task != "asr":
            # Keep the native SDK's message format for chat and generated images.
            # ASR also accepts an explicit text format from the caller.
            kwargs.pop("result_format", None)
        with dashscope_request_errors("DashScope call failed"):
            return resource.create(
                model=model,
                messages=messages,
                tools=tools,
                temperature=kwargs.pop("temperature", None),
                response_format=kwargs.pop("response_format", None),
                parameters=kwargs,
                **options,
            )

    @staticmethod
    def __convert_to_dashscope_messages(
        messages: Sequence[ChatMessage],
        api_type: str,
        *,
        task: _DashScopeTask | None,
    ) -> List[Dict[str, Any]]:
        """Use ordered parts for user media and image prompts."""
        provider = "DashScope"
        result = []
        for message in messages:
            blocks = (
                message.blocks[0].blocks
                if message.role == MessageRole.TOOL
                else message.blocks
            )
            content = []
            has_media = False
            for block in blocks:
                if isinstance(block, TextBlock):
                    content.append({"text": block.text})
                elif api_type == "text" and isinstance(block, MediaBlock):
                    raise UnsupportedContentBlockError.for_block(
                        provider,
                        block,
                        "the text interface accepts only text. For images or video, "
                        "use api_type='multimodal' with a compatible model. For audio "
                        "transcription, use task='asr' with a Qwen-Audio-ASR model",
                    )
                elif isinstance(block, ImageBlock | VideoBlock | AudioBlock):
                    if message.role != MessageRole.USER:
                        raise UnsupportedContentBlockError.for_block(
                            provider, block, "only user messages can carry media"
                        )
                    if isinstance(block, AudioBlock) and task != "asr":
                        raise UnsupportedContentBlockError.for_block(
                            provider,
                            block,
                            "audio input requires task='asr'",
                        )
                    if isinstance(block.source, Base64Source):
                        source = f"data:{block.media_type};base64,{block.source.data}"
                    else:
                        source = block.source.url
                        if urlsplit(source).scheme not in {"http", "https"}:
                            raise UnsupportedContentBlockError.for_block(
                                provider,
                                block,
                                "media sources must be HTTP(S) URLs or Base64 data",
                            )
                    content.append({block.type: source})
                    has_media = True
                elif not isinstance(block, ReasoningBlock | ToolCallBlock):
                    raise UnsupportedContentBlockError.for_block(
                        provider, block, "unsupported message content"
                    )
            native = {
                "role": message.role.value,
                "content": content
                if has_media or task == "image_generation"
                else "".join(p["text"] for p in content),
            }
            if message.tool_calls:
                native["tool_calls"] = [
                    {
                        "id": call.call_id,
                        "type": "function",
                        "function": {
                            "name": call.name,
                            "arguments": json.dumps(call.input),
                        },
                    }
                    for call in message.tool_calls
                ]
            if message.role == MessageRole.TOOL:
                native["tool_call_id"] = message.blocks[0].call_id
            result.append(native)
        return result


@stable(since=V1_0_0)
class DashScopeSetupConfiguration(BaseChatModelSetupConfiguration):
    """Initialization parameters for the DashScope chat setup."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.DASHSCOPE_SETUP

    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model", str, DEFAULT_MODEL, description="Name of the DashScope model to use."
    )
    TEMPERATURE: ClassVar[ResourceOption[float]] = ResourceOption(
        "temperature",
        float,
        constraint=NumericRange.closed_open(0.0, 2.0),
        description="The temperature to use for sampling.",
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        {},
        description="Additional DashScope parameters overriding named model parameters.",
    )
    EXTRACT_REASONING: Annotated[ResourceOption[bool], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "extract_reasoning",
            bool,
            False,
            description="Extract reasoning from the response into reasoning blocks.",
        )
    )
    API_TYPE: Annotated[ResourceOption[str], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "api_type",
            str,
            _DEFAULT_API_TYPE,
            constraint=AllowedValues(get_args(_DashScopeApiType)),
            description="Select the text or multimodal interface, or route by model name.",
        )
    )
    TASK: Annotated[ResourceOption[str], Experimental(since=V1_0_0)] = ResourceOption(
        "task",
        str,
        constraint=AllowedValues(get_args(_DashScopeTask)),
        description="Select transcription or image generation instead of chat.",
    )

    _MODEL_KEYS = ("model", "temperature", "extract_reasoning", "api_type", "task")

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Apply model overrides before validating the effective setup."""
        merged = dict(arguments)
        raw = merged.get("additional_kwargs")
        if isinstance(raw, Mapping):
            extras = dict(raw)
            for key in self._MODEL_KEYS:
                if key in extras:
                    merged[key] = extras.pop(key)
            merged["additional_kwargs"] = extras
        model = merged.get("model")
        if model is None:
            task = merged.get("task")
            if task in get_args(_DashScopeTask):
                msg = f"Specify a compatible model for task={task!r}."
                raise ValueError(msg)
            merged.pop("model", None)
        elif not isinstance(model, str):
            msg = "model: expected a string"
            raise ValueError(msg)
        elif not model.strip():
            msg = "Chat model setup model must not be blank."
            raise ValueError(msg)
        super().__init__(merged)
        if any(not isinstance(key, str) for key in self.get(self.ADDITIONAL_KWARGS)):
            msg = "additional_kwargs: expected string keys"
            raise ValueError(msg)


class DashScopeChatModelSetup(BaseChatModelSetup):
    """DashScope chat model setup which manages chat configuration and will internally
    call DashScope chat model connection to do chat.

    Attributes:
    ----------
    connection : str
        Name of the referenced connection. (Inherited from BaseChatModelSetup)
    model : str
        Defaults to ``qwen-plus`` for chat. Specify a compatible model for
        transcription or image generation.
    prompt : Optional[Union[Prompt, str]
        Prompt template or string for the model. (Inherited from BaseChatModelSetup)
    tools : Optional[List[str]]
        List of available tools to use in the chat. (Inherited from BaseChatModelSetup)
    temperature : float | None
        The temperature to use for sampling.
    additional_kwargs : Dict[str, Any]
        Additional model parameters for the DashScope API.
    extract_reasoning : bool
        If True, extracts reasoning content into reasoning blocks.
    api_type : Literal["auto", "text", "multimodal"]
        Defaults to ``auto``, which selects the interface by model name and
        falls back to ``text`` for unrecognized models.
    task : Literal["asr", "image_generation"] | None
        Select synchronous transcription or image generation and editing.
    """

    _setup_configuration: ClassVar[type[DashScopeSetupConfiguration]] = (
        DashScopeSetupConfiguration
    )

    temperature: float | None = Field(
        default=DashScopeSetupConfiguration.TEMPERATURE.get_default_value(),
        description=DashScopeSetupConfiguration.TEMPERATURE.get_description(),
    )
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=DashScopeSetupConfiguration.ADDITIONAL_KWARGS.get_default_value,
        description=DashScopeSetupConfiguration.ADDITIONAL_KWARGS.get_description(),
    )
    extract_reasoning: bool = Field(
        default=DashScopeSetupConfiguration.EXTRACT_REASONING.get_default_value(),
        description=DashScopeSetupConfiguration.EXTRACT_REASONING.get_description(),
    )
    api_type: _DashScopeApiType = Field(
        default=DashScopeSetupConfiguration.API_TYPE.get_default_value(),
        description=DashScopeSetupConfiguration.API_TYPE.get_description(),
    )
    task: _DashScopeTask | None = Field(
        default=DashScopeSetupConfiguration.TASK.get_default_value(),
        description=DashScopeSetupConfiguration.TASK.get_description(),
    )

    def __init__(
        self,
        connection: str,
        model: str | None = None,
        temperature: float
        | None = DashScopeSetupConfiguration.TEMPERATURE.get_default_value(),
        additional_kwargs: Dict[str, Any] | object = _UNSET,
        extract_reasoning: bool = DashScopeSetupConfiguration.EXTRACT_REASONING.get_default_value(),  # noqa: FBT001 - retain the existing positional constructor
        api_type: _DashScopeApiType = _DEFAULT_API_TYPE,
        task: _DashScopeTask | None = None,
        **kwargs: Any,
    ) -> None:
        """Initialize the setup from the declared model and common options."""
        if additional_kwargs is not _UNSET:
            kwargs["additional_kwargs"] = additional_kwargs
        super().__init__(
            connection=connection,
            model=model,
            temperature=temperature,
            extract_reasoning=extract_reasoning,
            api_type=api_type,
            task=task,
            **kwargs,
        )

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return the effective model fields and extra SDK options."""
        parameters = self.additional_kwargs.copy()
        for key in DashScopeSetupConfiguration._MODEL_KEYS:
            value = getattr(self, key)
            if value is None:
                parameters.pop(key, None)
            else:
                parameters[key] = value
        return parameters

    @override
    def _validate_structured_output_request(self) -> None:
        task = self.task
        if task in get_args(_DashScopeTask):
            msg = f"DashScope task {task!r} does not support output_schema."
            raise ValueError(msg)
