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
from typing import Any, Dict, List, Mapping, Sequence
from unittest.mock import MagicMock

import pytest
from pydantic import BaseModel, Field, ValidationError
from pyflink.common.typeinfo import BasicTypeInfo, RowTypeInfo

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    MessageRole,
    TextBlock,
    ToolResultBlock,
)
from flink_agentic_streams.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
    NativeStructuredOutputSupport,
    StructuredOutputStrategy,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.skills import SkillSourceSpec
from flink_agentic_streams.api.tests.model_configurations import ChatSetupConfiguration
from flink_agentic_streams.api.tools.tool import Tool, ToolType


class _MinimalChatModelSetup(BaseChatModelSetup):
    """Minimal subclass that omits the `model` field declaration.

    Used to assert the `model` field is inherited from `BaseChatModelSetup`.
    """

    _setup_configuration = ChatSetupConfiguration

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        """Return chat model settings derived from the inherited `model` field."""
        return {"model": self.model}


@pytest.mark.parametrize(
    ("overrides", "expected_model", "expected_tools"),
    [
        ({}, "default", []),
        ({"model": "other"}, "other", []),
        ({"tools": ["search"]}, "default", ["search"]),
    ],
)
def test_shared_parser_respects_provider_defaults_and_explicit_arguments(
    overrides, expected_model, expected_tools
):
    arguments = {
        "connection": "server",
        "structured_output_strategy": "auto",
        "temperature": 0.7,
        **overrides,
    }
    setup = _ProviderSetup(**arguments)
    assert setup.model == expected_model
    assert setup.tools == expected_tools
    assert setup.temperature == 0.7
    assert setup.structured_output_strategy == StructuredOutputStrategy.AUTO
    assert arguments["structured_output_strategy"] == "auto"


class _ProviderConfiguration(BaseChatModelSetupConfiguration):
    MODEL = ResourceOption("model", str, "default")
    TEMPERATURE = ResourceOption("temperature", float, 0.5)
    OPTIONS = (MODEL, TEMPERATURE)


class _ProviderSetup(BaseChatModelSetup):
    _setup_configuration = _ProviderConfiguration
    temperature: float


def test_request_options_reject_string_keys():
    class InvalidConfiguration(_ProviderConfiguration):
        OPTIONS = ("temperature",)

    with pytest.raises(TypeError, match="OPTIONS must contain ResourceOption"):
        InvalidConfiguration.from_arguments({"connection": "server"})


def test_request_options_must_reference_declared_instances():
    class InvalidConfiguration(_ProviderConfiguration):
        OPTIONS = (ResourceOption("temperature", float),)

    with pytest.raises(ValueError, match="Undeclared resource option: temperature"):
        InvalidConfiguration.from_arguments({"connection": "server"})


def test_provider_configuration_parses_only_supplied_overrides():
    extras = {"temperature": "0.7", "seed": 7}
    config = _ProviderConfiguration.from_arguments(
        {"connection": "server", "temperature": "bad", "additional_kwargs": extras}
    )
    assert config.get(config.TEMPERATURE) == 0.7
    assert config.get(config.ADDITIONAL_KWARGS) == {"seed": 7}
    assert extras["temperature"] == "0.7"
    assert config.parse_parameters({"seed": 8}) == {"seed": 8}
    assert config.parse_parameters({"temperature": "0"}) == {"temperature": 0.0}
    with pytest.raises(ValueError, match="temperature"):
        config.parse_parameters({"temperature": None})


def test_shared_configuration_validates_extras_and_overrides_without_named_options():
    class Setup(BaseChatModelSetup):
        _setup_configuration = BaseChatModelSetupConfiguration
        model: str = "default"

    with pytest.raises(ValueError, match="messages"):
        Setup(connection="server", additional_kwargs={"messages": []})

    setup = Setup(connection="server", additional_kwargs={"seed": 7})
    assert setup.model_kwargs == {"seed": 7}
    with pytest.raises(ValueError, match="additional_kwargs"):
        setup.chat([], tools=[], additional_kwargs={})


def test_returns_fresh_parameters_for_each_call():
    extras = {"seed": 7}
    setup = _ProviderSetup(connection="server", additional_kwargs=extras)
    extras.clear()
    setup.model_kwargs.clear()
    assert setup.model_kwargs == {"model": "default", "temperature": 0.5, "seed": 7}


def test_validates_only_the_effective_model_after_merging_extras():
    config = _ProviderConfiguration.from_arguments(
        {"connection": "server", "model": 42, "additional_kwargs": {"model": "0042"}}
    )
    assert config.get(config.MODEL) == "0042"
    with pytest.raises(ValueError, match="model"):
        _ProviderConfiguration.from_arguments(
            {
                "connection": "server",
                "model": "valid",
                "additional_kwargs": {"model": 42},
            }
        )


def test_rejects_numeric_model_at_setup_and_per_call():
    with pytest.raises(ValueError, match="model"):
        _ProviderConfiguration.from_arguments({"connection": "server", "model": 42})
    config = _ProviderConfiguration.from_arguments(
        {"connection": "server", "model": "42"}
    )
    with pytest.raises(ValueError, match="model"):
        config.parse_parameters({"model": 7})


@pytest.mark.parametrize(
    "extras", [None, "bad", {1: "value"}, {"additional_kwargs": {}}]
)
def test_rejects_invalid_additional_kwargs(extras):
    with pytest.raises(ValueError, match="additional_kwargs"):
        _ProviderConfiguration.from_arguments(
            {"connection": "server", "additional_kwargs": extras}
        )


@pytest.mark.parametrize("extras", [None, {}, {"seed": 7}])
def test_rejects_additional_kwargs_at_call_time(extras):
    setup = _ProviderSetup(connection="server")
    setup._resolved_connection = MagicMock(spec=BaseChatModelConnection)
    with pytest.raises(ValueError, match="additional_kwargs"):
        setup.chat([], tools=[], additional_kwargs=extras)


def test_chat_setup_requires_configuration() -> None:
    class MissingConfiguration(BaseChatModelSetup):
        pass

    with pytest.raises(TypeError, match="_setup_configuration"):
        MissingConfiguration(connection="c", model="m")


def test_custom_setup_validates_chat_overrides() -> None:
    setup = _MinimalChatModelSetup(connection="c", model="m")
    connection = MagicMock(spec=BaseChatModelConnection)
    setup._resolved_connection = connection
    messages = [ChatMessage.of(MessageRole.USER, "hi")]

    with pytest.raises(ValueError, match="additional_kwargs"):
        setup.chat(
            messages, tools=[], additional_kwargs={"tool_choice": "required", "seed": 7}
        )
    connection.chat.assert_not_called()

    setup.chat(messages, tools=[], tool_choice="required", seed=7)
    connection.chat.assert_called_once_with(messages, tools=[], model="m", seed=7)


@pytest.mark.parametrize("key", ["messages", "tools", "output_schema"])
def test_rejects_chat_arguments_in_extras_and_overrides(key):
    params = {key: None}
    with pytest.raises(ValueError, match=key):
        _ProviderConfiguration.from_arguments(
            {"connection": "server", "additional_kwargs": params}
        )
    with pytest.raises(ValueError, match=key):
        _ProviderConfiguration.parse_parameters(params)


def test_only_the_effective_setup_model_can_select_its_default_with_none():
    config = _ProviderConfiguration.from_arguments(
        {
            "connection": "server",
            "model": "custom",
            "additional_kwargs": {"model": None},
        }
    )
    assert config.get(config.MODEL) == "default"
    assert config.get(config.ADDITIONAL_KWARGS) == {}
    with pytest.raises(ValueError, match="model"):
        config.parse_parameters({"model": None})


def test_setup_instances_do_not_share_default_tools():
    first = _MinimalChatModelSetup(connection="server", model="llm")
    second = _MinimalChatModelSetup(connection="server", model="llm")
    first.tools.append("one")
    assert second.tools == []


@pytest.mark.parametrize(
    "key",
    [
        "connection",
        "prompt",
        "tools",
        "subagents",
        "skills",
        "allowed_commands",
        "allowed_script_dirs",
    ],
)
def test_shared_configuration_rejects_invalid_types(key):
    arguments = {"connection": "server", key: 42}
    for construct in (
        BaseChatModelSetupConfiguration.from_arguments,
        lambda values: _MinimalChatModelSetup(model="llm", **values),
    ):
        with pytest.raises(ValidationError) as error:
            construct(arguments)
        assert all(detail["loc"][0] == key for detail in error.value.errors())
        assert all(detail["input"] == 42 for detail in error.value.errors())


@pytest.mark.parametrize(
    "key", ["tools", "subagents", "skills", "allowed_commands", "allowed_script_dirs"]
)
def test_shared_configuration_and_setup_check_list_elements(key):
    arguments = {"connection": "server", key: [42]}
    for construct in (
        BaseChatModelSetupConfiguration.from_arguments,
        lambda values: _MinimalChatModelSetup(model="llm", **values),
    ):
        with pytest.raises(ValidationError) as error:
            construct(arguments)
        details = error.value.errors()
        assert all(detail["loc"][0] == key for detail in details)
        assert all(detail["loc"][-1] == 0 for detail in details)
        assert all(detail["input"] == 42 for detail in details)
        assert any(detail["type"] == "string_type" for detail in details)


def test_open_merges_resolved_skills_after_explicit_names():
    context = MagicMock(spec=ResourceContext)
    context.resolve_skill_names_for_sources.return_value = ["discovered", "explicit"]
    source = SkillSourceSpec(scheme="local", params={"path": "/skills"})
    setup = _MinimalChatModelSetup(
        connection="server",
        model="llm",
        skills=["explicit"],
        skills_sources=[source.model_dump()],
        resource_context=context,
    )
    setup.open()

    context.resolve_skill_names_for_sources.assert_called_once_with([source])
    assert setup.skills == ["explicit", "discovered"]


def test_skills_sources_preserves_nested_error_location():
    with pytest.raises(ValidationError) as error:
        _MinimalChatModelSetup(
            connection="server", model="llm", skills_sources=[{"scheme": 42}]
        )
    details = error.value.errors()
    assert len(details) == 1
    assert details[0]["loc"] == ("skills_sources", 0, "scheme")
    assert details[0]["type"] == "string_type"
    assert details[0]["input"] == 42


@pytest.mark.parametrize("arguments", [{}, {"connection": None}])
def test_shared_configuration_and_setup_require_connection(arguments):
    with pytest.raises(ValueError, match="connection"):
        BaseChatModelSetupConfiguration.from_arguments(arguments)
    with pytest.raises(ValidationError, match="connection"):
        _MinimalChatModelSetup(model="llm", **arguments)


@pytest.mark.parametrize("blank", ["", " ", "\t"])
def test_shared_configuration_and_setup_reject_blank_connection(blank):
    with pytest.raises(ValueError, match="connection: value must not be blank"):
        BaseChatModelSetupConfiguration.from_arguments({"connection": blank})
    with pytest.raises(ValueError, match="connection: value must not be blank"):
        _MinimalChatModelSetup(connection=blank, model="llm")


def test_model_is_a_provider_option():
    with pytest.raises(ValidationError, match="model"):
        BaseChatModelSetupConfiguration.from_arguments(
            {"connection": "c", "model": "m"}
        )
    for model in ("", " ", 42):
        with pytest.raises(ValidationError, match="model"):
            _MinimalChatModelSetup(connection="c", model=model)


class _Answer(BaseModel):
    """A representative BaseModel output schema."""

    text: str


class _StubTool(Tool):
    """Minimal tool stub; only its presence in the tools list matters."""

    @classmethod
    def tool_type(cls) -> ToolType:
        return ToolType.FUNCTION

    def call(self, *args: Any, **kwargs: Any) -> None:
        return None


class _RecordingConnection(BaseChatModelConnection):
    """Connection that captures the messages and kwargs it receives for inspection."""

    captured_messages: List[ChatMessage] = Field(default_factory=list)
    captured_kwargs: Dict[str, Any] = Field(default_factory=dict)
    captured_output_schema: OutputSchema | None = None

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        self.captured_messages = list(messages)
        self.captured_kwargs = dict(kwargs)
        self.captured_output_schema = output_schema
        return ChatResult(message=ChatMessage.assistant("ok"))


class _RecordingChatModelSetup(BaseChatModelSetup):
    """Subclass that lets tests inject a connection without calling open()."""

    _setup_configuration = ChatSetupConfiguration

    setup_params: Dict[str, Any] = Field(default_factory=dict)

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return dict(self.setup_params)


def _build_setup(
    prompt: Prompt,
) -> tuple[_RecordingChatModelSetup, _RecordingConnection]:
    setup = _RecordingChatModelSetup(connection="c", model="m", prompt=prompt)
    connection = _RecordingConnection()
    setup._resolved_connection = connection
    return setup, connection


def test_inherits_model_field_from_base() -> None:
    """A subclass that omits `model` still exposes it via inheritance."""
    setup = _MinimalChatModelSetup(connection="c", model="m1")
    assert setup.model == "m1"


def test_missing_model_raises_validation_error() -> None:
    """Constructing without `model` must raise a Pydantic ValidationError."""
    with pytest.raises(ValidationError):
        _MinimalChatModelSetup(connection="c")


def test_chat_fills_template_from_prompt_args_parameter() -> None:
    """chat() fills the prompt template from the `prompt_args` parameter."""
    prompt = Prompt.from_text(text="Task: {key}")
    setup, connection = _build_setup(prompt)

    setup.chat([], prompt_args={"key": "value"})

    assert len(connection.captured_messages) == 1
    assert connection.captured_messages[0].text == "Task: value"


def test_text_prompt_is_sent_as_system_message() -> None:
    """A text prompt becomes a SYSTEM message, as in Java."""
    prompt = Prompt.from_text(text="Task: {key}")
    setup, connection = _build_setup(prompt)

    setup.chat([ChatMessage.user("hi")], prompt_args={"key": "value"})

    assert [m.role for m in connection.captured_messages] == [
        MessageRole.SYSTEM,
        MessageRole.USER,
    ]
    assert connection.captured_messages[0].text == "Task: value"


def test_chat_does_not_read_template_vars_from_metadata() -> None:
    """chat() must not read template variables from ChatMessage.metadata."""
    prompt = Prompt.from_text(text="Task: {key}")
    setup, connection = _build_setup(prompt)

    user_message = ChatMessage.of(MessageRole.USER, "hello", metadata={"key": "value"})
    setup.chat([user_message], prompt_args={})

    assert len(connection.captured_messages) == 2
    assert connection.captured_messages[0].text == "Task: {key}"
    assert connection.captured_messages[1].text == "hello"


def test_chat_refills_template_on_subsequent_invocations() -> None:
    """Each chat() invocation must re-fill the prompt template from the args."""
    prompt = Prompt.from_text(text="Task: {key}")
    setup, connection = _build_setup(prompt)

    setup.chat([], prompt_args={"key": "v1"})
    assert len(connection.captured_messages) == 1
    assert connection.captured_messages[0].text == "Task: v1"

    tool_response = ChatMessage.tool(
        ToolResultBlock(call_id="call-1", blocks=[TextBlock(text="tool result {key}")])
    )
    setup.chat([tool_response], prompt_args={"key": "v1"})
    assert len(connection.captured_messages) == 2
    assert connection.captured_messages[0].text == "Task: v1"
    assert connection.captured_messages[1] == tool_response


def test_output_schema_guard_rejects_a_schema() -> None:
    """The guard refuses a schema a connection cannot translate natively.

    Dropping it instead would return an unconstrained response that the caller has no
    way to tell apart from a schema-conforming one.
    """
    connection = _RecordingConnection()
    schema = OutputSchema(output_schema=_Answer)

    with pytest.raises(NotImplementedError, match="_RecordingConnection"):
        connection._reject_unsupported_output_schema(schema)


def test_output_schema_guard_passes_through_none() -> None:
    """A caller on the prompt-engineering fallback passes None and is let through."""
    connection = _RecordingConnection()

    assert connection._reject_unsupported_output_schema(None) is None


def test_setup_routes_output_schema_through_to_connection() -> None:
    """chat() forwards a caller's ``output_schema`` on to the connection intact.

    The setup filters what reaches the connection, so a schema it dropped or consumed
    would leave the connection unable to apply one at all. That the schema cannot land
    in ``**kwargs`` is a separate, tree-wide invariant covered by the connection
    signature guard.
    """
    setup = _RecordingChatModelSetup(connection="c", model="m")
    connection = _RecordingConnection()
    setup._resolved_connection = connection

    schema = OutputSchema(output_schema=_Answer)
    setup.chat([], output_schema=schema)

    assert connection.captured_output_schema is schema


def test_structured_output_strategy_defaults_to_auto() -> None:
    """The setup policy defaults to AUTO when unset."""
    setup = _RecordingChatModelSetup(connection="c", model="m")

    assert setup.structured_output_strategy is StructuredOutputStrategy.AUTO


@pytest.mark.parametrize("raw", ["NATIVE", "native", "Native"])
def test_structured_output_strategy_coerces_name_and_value_case_insensitively(
    raw: str,
) -> None:
    """The policy coerces from either its name or its value, in any case.

    Java serializes this enum as its name ("NATIVE") and its own resolver accepts any
    case, so a Python side that only accepted the lowercase value would reject what
    Java sends.
    """
    setup = _RecordingChatModelSetup(
        connection="c", model="m", structured_output_strategy=raw
    )

    assert setup.structured_output_strategy is StructuredOutputStrategy.NATIVE


@pytest.mark.parametrize(
    "key",
    [
        "tools",
        "subagents",
        "allowed_commands",
        "allowed_script_dirs",
        "structured_output_strategy",
    ],
)
def test_shared_options_with_defaults_reject_explicit_none(key) -> None:
    """Explicit None must not bypass the common configuration contract."""
    arguments = {"connection": "c", key: None}
    with pytest.raises(ValueError, match=key):
        BaseChatModelSetupConfiguration.from_arguments(arguments)
    with pytest.raises(ValidationError, match=key):
        _RecordingChatModelSetup(model="m", **arguments)
    assert arguments[key] is None


@pytest.mark.parametrize("key", ["prompt", "skills", "skills_sources"])
def test_nullable_shared_options_accept_explicit_none(key) -> None:
    arguments = {"connection": "c", "model": "m", key: None}
    setup = _RecordingChatModelSetup(**arguments)
    assert getattr(setup, key) is None


@pytest.mark.parametrize("raw", ["bogus", ""])
def test_structured_output_strategy_rejects_unrecognized_value(raw: str) -> None:
    """Unrecognized values must not be mistaken for omitted arguments.

    Empty strings and unknown names are invalid, just like explicit None.
    Only an omitted argument uses AUTO.
    """
    with pytest.raises(ValidationError):
        _RecordingChatModelSetup(
            connection="c", model="m", structured_output_strategy=raw
        )


@pytest.mark.parametrize(
    ("strategy", "support", "expected"),
    [
        (
            StructuredOutputStrategy.AUTO,
            NativeStructuredOutputSupport.INFEASIBLE,
            False,
        ),
        (StructuredOutputStrategy.AUTO, NativeStructuredOutputSupport.FEASIBLE, False),
        (
            StructuredOutputStrategy.AUTO,
            NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
            True,
        ),
        (StructuredOutputStrategy.NATIVE, NativeStructuredOutputSupport.FEASIBLE, True),
        (
            StructuredOutputStrategy.NATIVE,
            NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
            True,
        ),
        (
            StructuredOutputStrategy.PROMPT,
            NativeStructuredOutputSupport.INFEASIBLE,
            False,
        ),
        (
            StructuredOutputStrategy.PROMPT,
            NativeStructuredOutputSupport.FEASIBLE,
            False,
        ),
        (
            StructuredOutputStrategy.PROMPT,
            NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
            False,
        ),
    ],
)
def test_strategy_resolves_against_connection_support(
    strategy: StructuredOutputStrategy,
    support: NativeStructuredOutputSupport,
    expected: bool,
) -> None:
    """AUTO goes native only when recommended, NATIVE whenever feasible, PROMPT never."""
    assert strategy.resolves_to_native(support) is expected


def test_native_strategy_raises_on_an_infeasible_request() -> None:
    """A forced native request with no native form fails rather than degrading."""
    with pytest.raises(ValueError, match="NATIVE"):
        StructuredOutputStrategy.NATIVE.resolves_to_native(
            NativeStructuredOutputSupport.INFEASIBLE
        )


def test_connection_rejects_unrecognized_constructor_argument() -> None:
    """An unknown/misspelled constructor argument must raise, not be dropped.

    Regression test: BaseChatModelConnection previously inherited pydantic's
    default extra="ignore" behavior, so a caller who mistyped a config key (or
    passed a key that only exists on a different language's implementation)
    saw no error and no effect -- the value was silently discarded.
    """
    with pytest.raises(ValidationError, match="not_a_real_field"):
        _RecordingConnection(not_a_real_field="oops")


def test_setup_rejects_unrecognized_constructor_argument() -> None:
    """Same guarantee as the connection, for BaseChatModelSetup."""
    with pytest.raises(ValidationError, match="not_a_real_field"):
        _RecordingChatModelSetup(connection="c", model="m", not_a_real_field="oops")


def test_default_query_is_infeasible() -> None:
    """A connection reports no schema applicable to any request by default."""
    connection = _RecordingConnection()
    model_kwargs = {"model": "gpt-4o"}

    # Both forms an OutputSchema wraps: a BaseModel subclass, which a connection with
    # a native branch could translate, and a RowTypeInfo, which none translates.
    assert (
        connection.supports_native_structured_output(
            OutputSchema(output_schema=_Answer), [], model_kwargs
        )
        is NativeStructuredOutputSupport.INFEASIBLE
    )
    assert (
        connection.supports_native_structured_output(
            OutputSchema(
                output_schema=RowTypeInfo(
                    field_types=[BasicTypeInfo.STRING_TYPE_INFO()],
                    field_names=["name"],
                )
            ),
            [],
            model_kwargs,
        )
        is NativeStructuredOutputSupport.INFEASIBLE
    )


def test_query_accepts_a_missing_schema_tools_and_kwargs() -> None:
    """A missing schema, missing tools or missing parameters must not raise.

    Each is an ordinary request to answer about rather than a misuse: an unconstrained
    request carries no schema, a request binding no tools may reach a builder as None
    rather than as an empty list, and a builder handed no parameters asks with the same
    None it was handed.
    """
    connection = _RecordingConnection()

    assert (
        connection.supports_native_structured_output(None, None, None)
        is NativeStructuredOutputSupport.INFEASIBLE
    )
    assert (
        connection.supports_native_structured_output(
            OutputSchema(output_schema=_Answer), None, None
        )
        is NativeStructuredOutputSupport.INFEASIBLE
    )


def test_query_does_not_consume_the_model_kwargs() -> None:
    """Answering leaves the mapping able to build the request it answered about.

    An override copying a request builder's ``pop`` idiom would hand that builder a
    mapping with the key already removed, so the contract is pinned on the default too.
    """
    connection = _RecordingConnection()
    model_kwargs = {"model": "gpt-4o", "temperature": 0.5}

    connection.supports_native_structured_output(
        OutputSchema(output_schema=_Answer), [], model_kwargs
    )

    assert model_kwargs == {"model": "gpt-4o", "temperature": 0.5}


def test_query_does_not_consume_the_tools() -> None:
    """The same tools go on to bind the request the answer was about.

    A connection whose native branch turns on whether any tool is bound would answer
    about one request and build another if answering emptied the list.
    """
    connection = _RecordingConnection()
    tool = _StubTool()
    tools = [tool]

    connection.supports_native_structured_output(
        OutputSchema(output_schema=_Answer), tools, {"model": "gpt-4o"}
    )

    assert tools == [tool]


class _StructuredRecordingConnection(_RecordingConnection):
    """Connection that answers the native structured-output query with a configured
    value and records what it was asked and which tools the chat bound.
    """

    support: NativeStructuredOutputSupport
    support_queries: int = 0
    queried_schema: OutputSchema | None = None
    queried_tools: List[Tool] | None = None
    queried_model_kwargs: Dict[str, Any] | None = None
    captured_tools: List[Tool] | None = None

    def supports_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> NativeStructuredOutputSupport:
        self.support_queries += 1
        self.queried_schema = output_schema
        self.queried_tools = None if tools is None else list(tools)
        self.queried_model_kwargs = None if model_kwargs is None else dict(model_kwargs)
        return self.support

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatMessage:
        self.captured_tools = None if tools is None else list(tools)
        return super().chat(messages, tools, output_schema, **kwargs)


_SETUP_PARAMS = {"model": "setup-model", "temperature": 0.1}


def _build_structured_setup(
    strategy: StructuredOutputStrategy,
    support: NativeStructuredOutputSupport = (
        NativeStructuredOutputSupport.NATIVE_RECOMMENDED
    ),
) -> tuple[_RecordingChatModelSetup, _StructuredRecordingConnection]:
    setup = _RecordingChatModelSetup(
        connection="c",
        model="m",
        structured_output_strategy=strategy,
    )
    setup.setup_params = dict(_SETUP_PARAMS)
    connection = _StructuredRecordingConnection(support=support)
    setup._resolved_connection = connection
    return setup, connection


def _row_output_schema() -> OutputSchema:
    return OutputSchema(
        output_schema=RowTypeInfo(
            field_types=[BasicTypeInfo.STRING_TYPE_INFO()], field_names=["name"]
        )
    )


@pytest.mark.parametrize(
    ("strategy", "support", "expected"),
    [
        (
            StructuredOutputStrategy.PROMPT,
            NativeStructuredOutputSupport.INFEASIBLE,
            False,
        ),
        (
            StructuredOutputStrategy.PROMPT,
            NativeStructuredOutputSupport.FEASIBLE,
            False,
        ),
        (
            StructuredOutputStrategy.PROMPT,
            NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
            False,
        ),
        (
            StructuredOutputStrategy.AUTO,
            NativeStructuredOutputSupport.INFEASIBLE,
            False,
        ),
        (StructuredOutputStrategy.AUTO, NativeStructuredOutputSupport.FEASIBLE, False),
        (
            StructuredOutputStrategy.AUTO,
            NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
            True,
        ),
        # None means the gate must reject the combination.
        (
            StructuredOutputStrategy.NATIVE,
            NativeStructuredOutputSupport.INFEASIBLE,
            None,
        ),
        (StructuredOutputStrategy.NATIVE, NativeStructuredOutputSupport.FEASIBLE, True),
        (
            StructuredOutputStrategy.NATIVE,
            NativeStructuredOutputSupport.NATIVE_RECOMMENDED,
            True,
        ),
    ],
)
def test_will_apply_native_structured_output_resolves_strategy(
    strategy: StructuredOutputStrategy,
    support: NativeStructuredOutputSupport,
    expected: bool | None,
) -> None:
    """The gate resolves the strategy against the answer for a toolless request.

    The question concerns a request carrying this schema, the setup's own parameters,
    and no tools even when the setup binds some.
    """
    setup, connection = _build_structured_setup(strategy, support)
    setup.tools = [_StubTool()]
    schema = OutputSchema(output_schema=_Answer)

    if expected is None:
        with pytest.raises(ValueError, match="NATIVE"):
            setup.will_apply_native_structured_output(schema)
    else:
        assert setup.will_apply_native_structured_output(schema) is expected

    assert connection.support_queries == 1
    assert connection.queried_schema is schema
    assert connection.queried_tools == []
    assert connection.queried_model_kwargs == _SETUP_PARAMS


@pytest.mark.parametrize("strategy", list(StructuredOutputStrategy))
def test_will_apply_native_structured_output_false_for_none_schema(
    strategy: StructuredOutputStrategy,
) -> None:
    """An unconstrained call never goes native, and the connection is not asked."""
    setup, connection = _build_structured_setup(strategy)

    assert setup.will_apply_native_structured_output(None) is False
    assert connection.support_queries == 0


@pytest.mark.parametrize(
    ("schema", "expected_description"),
    [
        (OutputSchema(output_schema=_Answer), f"{__name__}._Answer"),
        (_row_output_schema(), "RowTypeInfo(name: String)"),
    ],
)
def test_will_apply_native_structured_output_infeasible_message(
    schema: OutputSchema, expected_description: str
) -> None:
    """NATIVE on an infeasible schema names the connection and the wrapped schema."""
    setup, _ = _build_structured_setup(
        StructuredOutputStrategy.NATIVE, NativeStructuredOutputSupport.INFEASIBLE
    )

    with pytest.raises(ValueError) as excinfo:
        setup.will_apply_native_structured_output(schema)

    message = str(excinfo.value)
    assert (
        f"{_StructuredRecordingConnection.__module__}."
        f"{_StructuredRecordingConnection.__qualname__}"
    ) in message
    assert expected_description in message
    # The wrapper's own text is a field dump; the inner schema is named directly.
    assert "output_schema=" not in message


@pytest.mark.parametrize("strategy", list(StructuredOutputStrategy))
def test_will_apply_native_structured_output_requires_open(
    strategy: StructuredOutputStrategy,
) -> None:
    """A schema needs a resolved connection under every strategy."""
    setup = _RecordingChatModelSetup(
        connection="c", model="m", structured_output_strategy=strategy
    )

    with pytest.raises(TypeError, match=r"open\(\)") as excinfo:
        setup.will_apply_native_structured_output(OutputSchema(output_schema=_Answer))
    assert "will_apply_native_structured_output()" in str(excinfo.value)


@pytest.mark.parametrize("strategy", list(StructuredOutputStrategy))
def test_will_apply_native_structured_output_none_schema_without_connection(
    strategy: StructuredOutputStrategy,
) -> None:
    """An unconstrained call answers False even with no resolved connection."""
    setup = _RecordingChatModelSetup(
        connection="c", model="m", structured_output_strategy=strategy
    )

    assert setup.will_apply_native_structured_output(None) is False


def test_chat_with_tools_requires_open() -> None:
    """chat() given tools requires a resolved connection."""
    setup = _RecordingChatModelSetup(connection="c", model="m")

    with pytest.raises(TypeError, match=r"open\(\)"):
        setup.chat(
            [ChatMessage.of(MessageRole.USER, "hi")],
            tools=[],
            output_schema=OutputSchema(output_schema=_Answer),
        )


@pytest.mark.parametrize("tool_count", [0, 1], ids=["no-tools", "one-tool"])
def test_chat_with_tools_sends_messages_and_tools_as_given(tool_count: int) -> None:
    """Messages and tools go out as given, without the bound prompt, skill discovery
    or the bound tools.
    """
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.prompt = Prompt.from_text(text="Bound prompt")
    setup.skill_discovery_prompt = "Available skills"
    setup.tools = [_StubTool()]
    given = [_StubTool() for _ in range(tool_count)]
    messages = [ChatMessage.of(MessageRole.USER, "hi")]
    schema = OutputSchema(output_schema=_Answer)

    setup.chat(messages, prompt_args=None, tools=given, output_schema=schema)

    assert connection.captured_messages == messages
    assert connection.captured_tools is not None
    assert len(connection.captured_tools) == tool_count
    assert all(
        sent is expected
        for sent, expected in zip(connection.captured_tools, given, strict=True)
    )
    assert connection.captured_output_schema is schema


def test_chat_with_tools_merges_kwargs_over_model_kwargs() -> None:
    """Per-call parameters override the setup's parameters, as without tools."""
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    messages = [ChatMessage.of(MessageRole.USER, "hi")]
    schema = OutputSchema(output_schema=_Answer)

    setup.chat(messages, tools=[], output_schema=schema, temperature=0.9)
    assert connection.captured_kwargs == {"model": "setup-model", "temperature": 0.9}

    setup.chat(messages, tools=[], output_schema=schema)
    assert connection.captured_kwargs == _SETUP_PARAMS


@pytest.mark.parametrize("explicit", [True, False])
@pytest.mark.parametrize("prompt_args", [None, {}, {"task": "review"}])
def test_prompt_rendering_and_tool_binding_are_independent(prompt_args, explicit):
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.prompt = Prompt.from_text(text="Task: {task}")
    setup.skill_discovery_prompt = "skills"
    bound = _StubTool()
    setup.tools = [bound]
    messages = [ChatMessage.user("hi")]
    setup.chat(
        messages,
        prompt_args,
        tools=[] if explicit else None,
        schema_instruction="schema",
    )
    expected = (
        [] if prompt_args is None else ["Task: " + prompt_args.get("task", "{task}")]
    )
    expected.append("schema")
    if not explicit:
        expected.append("skills")
    assert [m.text for m in connection.captured_messages] == [*expected, "hi"]
    assert connection.captured_tools == ([] if explicit else [bound])
    assert messages == [ChatMessage.user("hi")]

    setup.chat(messages, tools=[])
    assert [m.text for m in connection.captured_messages] == ["Task: {task}", "hi"]


@pytest.mark.parametrize("call_kwargs", [{}, {"tools": []}], ids=["prepared", "given"])
def test_chat_without_output_schema_passes_no_output_schema_kwarg(
    call_kwargs: Dict[str, Any],
) -> None:
    """A call without a schema leaves ``output_schema`` out of the connection call."""
    setup = _RecordingChatModelSetup(connection="c", model="m")
    connection = MagicMock()
    setup._resolved_connection = connection
    message = ChatMessage.of(MessageRole.USER, "hi")

    setup.chat([message], **call_kwargs)

    connection.chat.assert_called_once_with([message], tools=[])


def _params_with_tool_choice() -> Dict[str, Any]:
    return {
        "model": "setup-model",
        "tool_choice": "auto",
        "tool_choice_option": "auto",
        "parallel_tool_calls": True,
        "top_p": 0.5,
    }


_STRIPPED_PARAMS = {"model": "setup-model", "top_p": 0.5}


@pytest.mark.parametrize("call_kwargs", [{"tools": []}, {}], ids=["given", "prepared"])
def test_chat_with_schema_and_no_tools_omits_tool_only_params(
    call_kwargs: Dict[str, Any],
) -> None:
    """Omit tool-only parameters without mutating the setup's parameters."""
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.setup_params = _params_with_tool_choice()

    setup.chat(
        [ChatMessage.of(MessageRole.USER, "hi")],
        output_schema=OutputSchema(output_schema=_Answer),
        **call_kwargs,
    )

    assert connection.captured_kwargs == _STRIPPED_PARAMS
    assert setup.setup_params == _params_with_tool_choice()


def test_plain_chat_without_tools_omits_tool_only_params() -> None:
    """A plain chat() on a setup without tools omits the tool-only parameters."""
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.setup_params = _params_with_tool_choice()

    setup.chat([ChatMessage.user("hi")], temperature=0.2, tool_choice="required")

    assert connection.captured_kwargs == {**_STRIPPED_PARAMS, "temperature": 0.2}
    assert setup.setup_params == _params_with_tool_choice()


@pytest.mark.parametrize(
    ("bound_tools", "call_kwargs"),
    [([], {"tools": [_StubTool()]}), ([_StubTool()], {})],
    ids=["given", "bound"],
)
def test_chat_with_schema_and_tools_keeps_tool_only_params(
    bound_tools: List[Tool], call_kwargs: Dict[str, Any]
) -> None:
    """A schema-carrying request that binds tools, given or bound, sends the
    tool-only parameters.
    """
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.setup_params = _params_with_tool_choice()
    setup.tools = bound_tools

    setup.chat(
        [ChatMessage.of(MessageRole.USER, "hi")],
        output_schema=OutputSchema(output_schema=_Answer),
        **call_kwargs,
    )

    assert connection.captured_kwargs == _params_with_tool_choice()


def test_will_apply_native_structured_output_queries_without_tool_only_params() -> None:
    """The gate asks about the same parameters the schema-carrying request sends."""
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.setup_params = _params_with_tool_choice()

    schema = OutputSchema(output_schema=_Answer)
    overrides = {"model": "fast", "temperature": 0.1}
    setup.will_apply_native_structured_output_with_params(schema, overrides)
    assert connection.queried_model_kwargs == {**_STRIPPED_PARAMS, **overrides}

    setup.will_apply_native_structured_output(schema)
    assert connection.queried_model_kwargs == _STRIPPED_PARAMS


@pytest.mark.parametrize(
    "output_schema",
    [None, OutputSchema(output_schema=_Answer)],
    ids=["no-schema", "schema"],
)
def test_chat_without_tools_sends_the_prepared_request_and_bound_tools(
    output_schema: OutputSchema | None,
) -> None:
    """chat() without tools renders the bound prompt, injects skill discovery and
    binds the setup's tools, with or without a schema.
    """
    prompt = Prompt.from_messages(
        messages=[
            ChatMessage.of(MessageRole.SYSTEM, "You are terse."),
            ChatMessage.of(MessageRole.USER, "Task: {task}"),
        ]
    )
    bound = _StubTool()
    setup = _RecordingChatModelSetup(
        connection="c", model="m", prompt=prompt, tools=[bound]
    )
    setup.skill_discovery_prompt = "Available skills"
    connection = _StructuredRecordingConnection(
        support=NativeStructuredOutputSupport.INFEASIBLE
    )
    setup._resolved_connection = connection

    setup.chat(
        [ChatMessage.of(MessageRole.USER, "")],
        prompt_args={"task": 7},
        output_schema=output_schema,
        top_p=1,
    )

    assert [(m.role, m.text) for m in connection.captured_messages] == [
        (MessageRole.SYSTEM, "You are terse."),
        (MessageRole.SYSTEM, "Available skills"),
        (MessageRole.USER, "Task: 7"),
    ]
    assert connection.captured_tools is not None
    assert len(connection.captured_tools) == 1
    assert connection.captured_tools[0] is bound
    assert connection.captured_output_schema is output_schema
    assert connection.captured_kwargs == {"top_p": 1}


def test_prepared_chat_inserts_instructions_before_user_only_prompt() -> None:
    """Each call adds only its own instructions and leaves the rendered prompt intact."""
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.prompt = Prompt.from_messages([ChatMessage.user("Task: {task}")])
    setup.skill_discovery_prompt = "skills"
    rendered = setup.render_prompt([], {"task": "review"})
    task = ChatMessage.user("Task: review")

    setup.chat(rendered, prompt_args=None, schema_instruction="schema")
    assert connection.captured_messages == [
        ChatMessage.system("schema"),
        ChatMessage.system("skills"),
        task,
    ]

    setup.chat(rendered, prompt_args=None)
    assert connection.captured_messages == [ChatMessage.system("skills"), task]
    assert rendered == [task]


def test_empty_tools_drop_tool_only_params_without_schema() -> None:
    setup, connection = _build_structured_setup(StructuredOutputStrategy.AUTO)
    setup.setup_params = _params_with_tool_choice()
    setup.chat(
        [ChatMessage.user("finish")], tools=[], temperature=0.2, tool_choice="required"
    )
    assert connection.captured_tools == []
    assert connection.captured_kwargs == {**_STRIPPED_PARAMS, "temperature": 0.2}
    assert setup.setup_params == _params_with_tool_choice()
