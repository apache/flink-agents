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
import math
import uuid
from typing import Annotated, Any, ClassVar, Dict, List, Literal, Mapping, Sequence

from ollama import Client, Image, Message
from pydantic import Field
from typing_extensions import override

from flink_agents.api.agents.types import (
    OutputSchema,
    native_output_model,
    render_output_schema,
)
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import (
    Base64Source,
    ChatMessage,
    ImageBlock,
    MediaBlock,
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

DEFAULT_TIMEOUT = 60.0
_UNSET = object()
_NULL_SCHEMA = {"type": "null"}


def _native_format(output_schema: Any) -> Dict[str, Any] | None:
    """Build the Ollama ``format`` payload for a native structured-output request.

    Returns ``None`` (leaving the request unconstrained) unless the schema is a
    ``BaseModel`` subclass. A ``RowTypeInfo`` schema is skipped so it keeps the
    prompt-engineering fallback. A schema that cannot be rendered raises through
    ``render_output_schema``, naming the model, like the other connections.
    """
    model = native_output_model(output_schema)
    if model is None:
        return None
    return render_output_schema(model, lambda m: m.model_json_schema())


def _to_ollama_tool(tool: Tool) -> Dict[str, Any]:
    """Build the Ollama tool payload for ``tool``, leaving its metadata unchanged.

    The Ollama SDK keeps only ``type``, ``items``, ``description`` and ``enum`` of a
    tool parameter, so a nullable parameter written as ``anyOf`` would reach the
    model without a type. Such a parameter is sent with a type list instead.
    """
    payload = to_openai_tool(metadata=tool.metadata)
    parameters = payload["function"]["parameters"]
    properties = parameters.get("properties")
    if isinstance(properties, dict):
        parameters["properties"] = {
            name: _nullable_as_type_list(schema) for name, schema in properties.items()
        }
    return payload


def _nullable_as_type_list(schema: Any) -> Any:
    """Rewrite a nullable ``anyOf`` of one typed schema as a type list.

    ``anyOf: [<schema with a single type>, {"type": "null"}]`` becomes that schema
    with ``"type": [<type>, "null"]``, and ``None`` is appended to its ``enum`` if it
    has one. This is how Java's ``FunctionSchema`` writes a nullable parameter.

    The schema is not assumed to come from ``FunctionSchema``, since an MCP tool
    passes on the schema its server provides. A schema of any other shape is returned
    unchanged.
    """
    branches = schema.get("anyOf") if isinstance(schema, dict) else None
    if (
        not isinstance(branches, list)
        or len(branches) != 2
        or _NULL_SCHEMA not in branches
    ):
        return schema
    non_null = branches[1] if branches[0] == _NULL_SCHEMA else branches[0]
    type_name = non_null.get("type") if isinstance(non_null, dict) else None
    if not isinstance(type_name, str) or type_name == "null":
        return schema

    rewritten = {**non_null, **schema, "type": [type_name, "null"]}
    del rewritten["anyOf"]
    enum = rewritten.get("enum")
    if isinstance(enum, list) and None not in enum:
        rewritten["enum"] = [*enum, None]
    return rewritten


@stable(since=V1_0_0)
class OllamaConnectionConfiguration(ResourceConfiguration):
    """Initialization parameters for the Ollama chat connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.OLLAMA_CONNECTION

    HOST: ClassVar[ResourceOption[str]] = ResourceOption(
        "host", str, required=True, description="Base URL of the Ollama server."
    )
    TIMEOUT: ClassVar[ResourceOption[float]] = ResourceOption(
        "timeout",
        float,
        DEFAULT_TIMEOUT,
        constraint=NumericRange.greater_than(0.0),
        description="Request timeout in seconds.",
    )


class OllamaChatModelConnection(BaseChatModelConnection):
    """Ollama ChatModelServer which manage the connection to the Ollama server.

    Visit https://ollama.com/ to download and install Ollama.

    Run `ollama serve` to start a server.

    Run `ollama pull <name>` to download a model to run.

    Attributes:
    ----------
    host : str
        Base url the model is hosted under.
    timeout : float
        The timeout for making http request to Ollama API server.
    """

    host: str = Field(
        min_length=1,
        description=OllamaConnectionConfiguration.HOST.get_description(),
    )
    timeout: float = Field(
        default=OllamaConnectionConfiguration.TIMEOUT.get_default_value(),
        description=OllamaConnectionConfiguration.TIMEOUT.get_description(),
    )

    __client: Client = None

    def __init__(
        self,
        host: str,
        timeout: float = OllamaConnectionConfiguration.TIMEOUT.get_default_value(),
        **kwargs: Any,
    ) -> None:
        """Init method."""
        options = OllamaConnectionConfiguration
        config = options.from_arguments(
            {
                options.HOST.get_key(): host,
                options.TIMEOUT.get_key(): timeout,
            }
        )
        super().__init__(
            host=config.get(options.HOST),
            timeout=config.get(options.TIMEOUT),
            **kwargs,
        )

    @property
    def client(self) -> Client:
        """Return ollama client."""
        if self.__client is None:
            self.__client = Client(host=self.host, timeout=self.timeout)
        return self.__client

    @override
    def supports_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> NativeStructuredOutputSupport:
        """``NATIVE_RECOMMENDED`` whenever the request is feasible, for any model.

        Feasibility comes from the same helper ``chat`` uses to decide its native
        branch. Capability is deliberately independent of the model: schema-constrained
        decoding is applied by the Ollama server's sampler rather than by the model, so
        it holds for every model served by a server at or above v0.5.0. There is also
        no model-level signal to key on. Ollama's model capability
        set -- completion, tools, insert, vision, embedding, thinking, image, audio --
        carries nothing schema-related, ``/api/show`` reports exactly that set, and
        ``/api/version`` reports only a version string. Since a server runs arbitrary
        local models, any allowlist would be invented, and would report not-capable for
        models that do work.

        Three deployments break the guarantee, none of them distinguishable from a model
        name: a server below v0.5.0 rejects the ``format`` field with HTTP 400; Ollama
        Cloud accepts the request but does not enforce the schema; and the MLX runner
        accepts the field and drops it.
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
        """Whether a request built from these inputs would carry a native ``format``,
        leaving the effective model's capability out of the answer.

        Only a ``BaseModel`` subclass has a native translation here; a ``RowTypeInfo``
        wrapped in ``OutputSchema``, or no schema at all, has none and keeps the
        prompt-engineering fallback. Since this connection's capability is
        unconditional, the schema form is the whole of what it can report infeasible.

        Neither the tools nor the parameters are read: this connection sends a native
        schema alongside bound tools, and the one parameter that would bear on the
        answer is the model, which is the capability question this excludes.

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

        Parameters
        ----------
        messages : Sequence[ChatMessage]
            Input message sequence.
        tools : Optional[List[Tool]]
            List of tools that can be called by the model.
        output_schema : OutputSchema | None
            The schema the response should conform to, or ``None`` for an unconstrained
            response. A ``BaseModel`` schema is sent as Ollama's native ``format``
            argument so the server constrains decoding to it; any other schema form,
            notably a ``RowTypeInfo``, keeps the prompt-engineering fallback.
        **kwargs : Any
            Additional parameters passed to the model service (e.g., temperature,
            num_ctx, etc.)

        Returns:
        -------
        ChatResult
            Model response envelope
        """
        ollama_messages = self.__convert_to_ollama_messages(messages)

        # Convert tool format
        ollama_tools = None
        if tools is not None:
            ollama_tools = [_to_ollama_tool(tool) for tool in tools]

        # Snapshotted before the pop below, so the feasibility check is asked with the
        # parameters as they arrived rather than with a mapping this path has already
        # stripped. No term of today's answer reads them; the shape is what keeps a
        # term added later from answering about a request other than the one built.
        raw_kwargs = dict(kwargs)

        model_name = kwargs.pop("model")
        extract_reasoning = kwargs.pop("extract_reasoning", False)
        request_kwargs = {
            key: value
            for key in ("think", "keep_alive")
            if (value := kwargs.pop(key, None)) is not None
        }

        # Native structured output applies only for a BaseModel schema; any other schema
        # form, such as a RowTypeInfo wrapped in OutputSchema, keeps the
        # prompt-engineering fallback. The schema is a request field of its own rather
        # than a sampling option, so it is passed as the format argument, which is
        # omitted altogether when no native translation applies.
        #
        # Feasibility is asked rather than restated, so a caller asking the same
        # question gets the answer this branch acts on.
        format_kwargs: Dict[str, Any] = {}
        if self._can_apply_native_structured_output(output_schema, tools, raw_kwargs):
            format_kwargs = {"format": _native_format(output_schema)}

        response = self.client.chat(
            model=model_name,
            messages=ollama_messages,
            stream=False,
            tools=ollama_tools,
            options=kwargs,
            **request_kwargs,
            **format_kwargs,
        )

        blocks = []
        content = response.message.content or ""
        reasoning = getattr(response.message, "thinking", None)
        if extract_reasoning:
            content, extracted = self._extract_reasoning(content)
            reasoning = reasoning or extracted
            if reasoning:
                blocks.append(ReasoningBlock(text=reasoning))
        if content:
            blocks.append(TextBlock(text=content))
        blocks.extend(
            ToolCallBlock(
                call_id=getattr(call, "id", None) or str(uuid.uuid4()),
                name=call.function.name,
                input=call.function.arguments,
            )
            for call in response.message.tool_calls or []
        )
        reason = getattr(response, "done_reason", None)
        return ChatResult(
            message=ChatMessage.assistant(blocks),
            model=model_name,
            usage=TokenUsage(
                prompt_tokens=response.prompt_eval_count,
                completion_tokens=response.eval_count,
            ),
            finish_reason=reason,
        )

    @staticmethod
    def __convert_to_ollama_messages(messages: Sequence[ChatMessage]) -> List[Message]:
        # Preserve text, user images and tool calls. Reasoning is
        # stored for inspection, never flattened into assistant text or replayed.
        ollama_messages = []
        for message in messages:
            images = _ollama_images(message)
            text = []
            calls = []
            blocks = message.blocks
            if message.role == MessageRole.TOOL:
                blocks = message.blocks[0].blocks
            for block in blocks:
                if isinstance(block, TextBlock):
                    text.append(block.text)
                elif isinstance(block, ToolCallBlock):
                    calls.append(
                        Message.ToolCall(
                            function=Message.ToolCall.Function(
                                name=block.name, arguments=dict(block.input)
                            )
                        )
                    )
                elif isinstance(block, ReasoningBlock):
                    continue
                elif isinstance(block, MediaBlock) and message.role == MessageRole.USER:
                    # Validated and attached separately by _ollama_images.
                    continue
                else:
                    msg = "Ollama"
                    raise UnsupportedContentBlockError.for_block(
                        msg,
                        block,
                        "this adapter supports text and tool calls only",
                    )
            ollama_messages.append(
                Message(
                    role=message.role.value,
                    content="".join(text),
                    tool_calls=calls or None,
                    images=images,
                )
            )
        return ollama_messages


def _unsupported(block: MediaBlock, reason: str) -> UnsupportedContentBlockError:
    return UnsupportedContentBlockError.for_block("Ollama", block, reason)


def _ollama_images(message: ChatMessage) -> List[Image] | None:
    """Return the images of a user message, in block order.

    Ollama takes inline image data only, attached to the message rather than
    interleaved with its text; any other media raises
    UnsupportedContentBlockError. Returns None when the message has no media,
    so a text-only request is unchanged.
    """
    images = []
    blocks = (
        message.blocks[0].blocks if message.role == MessageRole.TOOL else message.blocks
    )
    for block in blocks:
        if not isinstance(block, MediaBlock):
            continue
        if message.role != MessageRole.USER:
            reason = (
                f"only user messages can carry media, not {message.role.value} messages"
            )
            raise _unsupported(block, reason)
        if not isinstance(block, ImageBlock):
            raise _unsupported(block, "Ollama accepts images only")
        if not isinstance(block.source, Base64Source):
            raise _unsupported(block, "Ollama takes base64 image data, not a URL")
        try:
            # Bytes rather than the string: the client re-encodes bytes, whereas a
            # string is first tried as a file path.
            data = base64.b64decode(block.source.data, validate=True)
        except binascii.Error as e:
            msg = "An image block's base64 data could not be decoded."
            raise ValueError(msg) from e
        images.append(Image(value=data))
    return images or None


@stable(since=V1_0_0)
class OllamaSetupConfiguration(BaseChatModelSetupConfiguration):
    """Initialization parameters for the Ollama chat setup."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.OLLAMA_SETUP

    TEMPERATURE: ClassVar[ResourceOption[float]] = ResourceOption(
        "temperature",
        float,
        constraint=NumericRange.at_least(0.0),
        description="The temperature to use for sampling.",
    )
    NUM_CTX: ClassVar[ResourceOption[int]] = ResourceOption(
        "num_ctx",
        int,
        constraint=NumericRange.greater_than(0),
        description="The maximum number of context tokens for the model.",
    )
    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        {},
        description="Additional Ollama parameters overriding named setup parameters.",
    )
    KEEP_ALIVE: ClassVar[ResourceOption[object]] = ResourceOption(
        "keep_alive",
        object,
        description="Duration string or seconds to keep the model loaded; null uses the server default.",
    )
    THINK: ClassVar[ResourceOption[object]] = ResourceOption(
        "think",
        object,
        description="Thinking mode: true, false, low, medium, or high.",
    )
    EXTRACT_REASONING: Annotated[ResourceOption[bool], Experimental(since=V1_0_0)] = (
        ResourceOption(
            "extract_reasoning",
            bool,
            True,
            description="Extract reasoning from the response into reasoning blocks.",
        )
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate inherited parameters and Ollama-specific value types."""
        super().__init__(arguments)
        if self.get(self.MODEL) is None:
            msg = "model: required for Ollama setups"
            raise ValueError(msg)
        think = self.get(self.THINK)
        if (
            think is not None
            and not isinstance(think, bool)
            and think not in ("low", "medium", "high")
        ):
            msg = "think: expected a boolean or low, medium, high"
            raise ValueError(msg)
        keep_alive = self.get(self.KEEP_ALIVE)
        if keep_alive is not None and (
            isinstance(keep_alive, bool)
            or not isinstance(keep_alive, float | int | str)
            or (isinstance(keep_alive, float | int) and not math.isfinite(keep_alive))
        ):
            msg = "keep_alive: expected a duration string or number of seconds"
            raise ValueError(msg)
        if any(not isinstance(key, str) for key in self.get(self.ADDITIONAL_KWARGS)):
            msg = "additional_kwargs: expected string keys"
            raise ValueError(msg)
        if self.get(self.ADDITIONAL_KWARGS):
            self._model_parameters()

    def _model_parameters(self) -> Dict[str, Any]:
        """Return merged parameters, validating overrides of declared model fields."""
        options = (
            self.MODEL,
            self.TEMPERATURE,
            self.NUM_CTX,
            self.KEEP_ALIVE,
            self.THINK,
            self.EXTRACT_REASONING,
        )
        parameters = {option.get_key(): self.get(option) for option in options}
        parameters.update(self.get(self.ADDITIONAL_KWARGS))
        if self.get(self.ADDITIONAL_KWARGS):
            effective = type(self).from_arguments(
                {
                    "connection": self.get(self.CONNECTION),
                    **{
                        option.get_key(): parameters[option.get_key()]
                        for option in options
                    },
                }
            )
            parameters.update(
                {option.get_key(): effective.get(option) for option in options}
            )
        known_keys = {option.get_key() for option in options}
        return {
            key: value
            for key, value in parameters.items()
            if value is not None or key not in known_keys
        }


class OllamaChatModelSetup(BaseChatModelSetup):
    """Ollama chat model setup which manages chat configuration and will internally
    call ollama chat model connection to do chat.

    Attributes:
    ----------
    connection : str
        Name of the referenced connection. (Inherited from BaseChatModelSetup)
    model : str
        Model name to use. (Inherited from BaseChatModelSetup)
    prompt : Optional[Union[Prompt, str]
        Prompt template or string for the model. (Inherited from BaseChatModelSetup)
    tools : Optional[List[str]]
        List of available tools to use in the chat. (Inherited from BaseChatModelSetup)
    temperature : float | None
        The temperature to use for sampling.
    num_ctx : int | None
        The maximum number of context tokens for the model.
    additional_kwargs : Dict[str, Any]
        Additional model parameters for the Ollama API.
    keep_alive : Optional[Union[float, str]]
        Controls how long the model will stay loaded into memory following the
        request. None uses the Ollama server default.
    extract_reasoning : bool
        If True, extracts content within <think></think> tags from the response and
        stores it in a ReasoningBlock.
    """

    temperature: float | None = Field(
        default=OllamaSetupConfiguration.TEMPERATURE.get_default_value(),
        description=OllamaSetupConfiguration.TEMPERATURE.get_description(),
    )

    num_ctx: int | None = Field(
        default=OllamaSetupConfiguration.NUM_CTX.get_default_value(),
        description=OllamaSetupConfiguration.NUM_CTX.get_description(),
    )
    additional_kwargs: Dict[str, Any] = Field(
        default_factory=OllamaSetupConfiguration.ADDITIONAL_KWARGS.get_default_value,
        description=OllamaSetupConfiguration.ADDITIONAL_KWARGS.get_description(),
    )
    keep_alive: float | str | None = Field(
        default=OllamaSetupConfiguration.KEEP_ALIVE.get_default_value(),
        description=OllamaSetupConfiguration.KEEP_ALIVE.get_description(),
    )
    extract_reasoning: bool = Field(
        default=OllamaSetupConfiguration.EXTRACT_REASONING.get_default_value(),
        description=OllamaSetupConfiguration.EXTRACT_REASONING.get_description(),
    )

    think: bool | Literal["low", "medium", "high"] | None = Field(
        default=OllamaSetupConfiguration.THINK.get_default_value(),
        description=OllamaSetupConfiguration.THINK.get_description(),
    )

    def __init__(
        self,
        connection: str,
        model: str,
        temperature: float
        | None = OllamaSetupConfiguration.TEMPERATURE.get_default_value(),
        num_ctx: int | None = OllamaSetupConfiguration.NUM_CTX.get_default_value(),
        additional_kwargs: Dict[str, Any] | object = _UNSET,
        keep_alive: float
        | str
        | None = OllamaSetupConfiguration.KEEP_ALIVE.get_default_value(),
        think: bool
        | Literal["low", "medium", "high"]
        | None = OllamaSetupConfiguration.THINK.get_default_value(),
        extract_reasoning: bool = OllamaSetupConfiguration.EXTRACT_REASONING.get_default_value(),  # noqa: FBT001 - retain the existing positional constructor
        **kwargs: Any,
    ) -> None:
        """Init method."""
        options = OllamaSetupConfiguration
        config = options.from_arguments(
            {
                "connection": connection,
                "model": model,
                "temperature": temperature,
                "num_ctx": num_ctx,
                **(
                    {"additional_kwargs": additional_kwargs}
                    if additional_kwargs is not _UNSET
                    else {}
                ),
                "keep_alive": keep_alive,
                "think": think,
                "extract_reasoning": extract_reasoning,
                **{
                    key: value
                    for key, value in kwargs.items()
                    if key not in {"resource_context", "skill_discovery_prompt"}
                },
            }
        )
        super().__init__(
            connection=config.get(options.CONNECTION),
            model=config.get(options.MODEL),
            temperature=config.get(options.TEMPERATURE),
            num_ctx=config.get(options.NUM_CTX),
            additional_kwargs=config.get(options.ADDITIONAL_KWARGS),
            keep_alive=config.get(options.KEEP_ALIVE),
            think=config.get(options.THINK),
            extract_reasoning=config.get(options.EXTRACT_REASONING),
            **kwargs,
        )

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return ollama model configuration."""
        base_kwargs = {
            "model": self.model,
            "temperature": self.temperature,
            "num_ctx": self.num_ctx,
            "keep_alive": self.keep_alive,
            "think": self.think,
            "extract_reasoning": self.extract_reasoning,
        }
        return OllamaSetupConfiguration.from_arguments(
            {
                "connection": self.connection,
                **base_kwargs,
                "additional_kwargs": self.additional_kwargs,
            }
        )._model_parameters()
