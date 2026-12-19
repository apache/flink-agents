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
import os
from typing import Any, Dict
from unittest.mock import MagicMock, create_autospec

import pytest
from pydantic import ValidationError

from flink_agents.api.chat_message import (
    ChatMessage,
    MessageRole,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agents.api.resource import Resource, ResourceName, ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.integrations.chat_models.watsonx import watsonx_chat_model
from flink_agents.integrations.chat_models.watsonx.watsonx_chat_model import (
    DEFAULT_MODEL,
    WatsonxChatModelConnection,
    WatsonxChatModelSetup,
    WatsonxConnectionConfiguration,
    WatsonxSetupConfiguration,
    convert_to_watsonx_messages,
)

test_model = os.environ.get("WATSONX_CHAT_MODEL", DEFAULT_MODEL)
credentials_available = (
    "WATSONX_URL" in os.environ
    and ("WATSONX_API_KEY" in os.environ or "WATSONX_TOKEN" in os.environ)
) and ("WATSONX_PROJECT_ID" in os.environ or "WATSONX_SPACE_ID" in os.environ)


@pytest.fixture(autouse=True)
def _isolate_offline_credentials(
    request: pytest.FixtureRequest, monkeypatch: pytest.MonkeyPatch
) -> None:
    if request.node.get_closest_marker("integration"):
        return
    for var in (
        "WATSONX_URL",
        "WATSONX_API_KEY",
        "WATSONX_TOKEN",
        "WATSONX_PROJECT_ID",
        "WATSONX_SPACE_ID",
    ):
        monkeypatch.delenv(var, raising=False)


def _fake_connection(**kwargs: Any) -> WatsonxChatModelConnection:
    """Create a connection with fake credentials for offline tests."""
    return WatsonxChatModelConnection(
        url=kwargs.pop("url", "https://us-south.ml.cloud.ibm.com"),
        api_key=kwargs.pop("api_key", "fake-key"),
        project_id=kwargs.pop("project_id", "fake-project"),
        **kwargs,
    )


@pytest.mark.integration
@pytest.mark.skipif(
    not credentials_available, reason="watsonx.ai credentials are not set"
)
def test_watsonx_chat() -> None:
    """Test basic chat functionality of WatsonxChatModelConnection."""
    connection = WatsonxChatModelConnection()
    response = connection.chat(
        [ChatMessage.of(MessageRole.USER, "Hello!")], model=test_model
    )
    assert response is not None
    assert response.text is not None
    assert response.text.strip() != ""
    assert response.message.role == MessageRole.ASSISTANT


def _mock_chat_response(
    message: Dict[str, Any], finish_reason: str = "stop"
) -> Dict[str, Any]:
    return {
        "id": "chatcmpl-1",
        "model_id": test_model,
        "choices": [{"index": 0, "message": message, "finish_reason": finish_reason}],
        "usage": {
            "prompt_tokens": 100,
            "completion_tokens": 50,
            "total_tokens": 150,
        },
    }


def test_watsonx_chat_mocked(monkeypatch: pytest.MonkeyPatch) -> None:
    """Test chat response handling and params passing (mock watsonx client)."""
    mock_model = MagicMock()
    mock_model.chat.return_value = _mock_chat_response(
        {"role": "assistant", "content": "Hello there!"}
    )
    model_inference = MagicMock(return_value=mock_model)
    monkeypatch.setattr(
        "flink_agents.integrations.chat_models.watsonx.watsonx_chat_model.ModelInference",
        model_inference,
    )

    connection = _fake_connection()
    api_client = MagicMock()
    connection._client = api_client

    def get_resource(name: str, type: ResourceType) -> Resource:
        return connection

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    llm = WatsonxChatModelSetup(
        model=test_model,
        connection="watsonx",
        temperature=0.5,
        max_completion_tokens=256,
        additional_kwargs={"top_p": 0.9},
        resource_context=mock_ctx,
    )

    llm.open()

    response = llm.chat([ChatMessage.of(MessageRole.USER, "Hello!")], top_p=0.5)

    mock_model.chat.assert_called_once()
    call_kwargs = mock_model.chat.call_args.kwargs
    assert call_kwargs["messages"] == [{"role": "user", "content": "Hello!"}]
    assert call_kwargs["params"] == {
        "temperature": 0.5,
        "max_completion_tokens": 256,
        "top_p": 0.5,
    }

    assert response.message.role == MessageRole.ASSISTANT
    assert response.text == "Hello there!"
    assert response.model == test_model
    assert response.usage.prompt_tokens == 100
    assert response.usage.completion_tokens == 50
    assert response.finish_reason == "stop"
    model_inference.assert_called_once_with(
        model_id=test_model,
        api_client=api_client,
        project_id="fake-project",
        space_id=None,
        max_retries=0,
    )


def _setup_llm(
    mock_model: MagicMock, monkeypatch: pytest.MonkeyPatch, **kwargs: Any
) -> WatsonxChatModelSetup:
    model_inference = MagicMock(return_value=mock_model)
    monkeypatch.setattr(
        "flink_agents.integrations.chat_models.watsonx.watsonx_chat_model.ModelInference",
        model_inference,
    )

    connection = _fake_connection()
    connection._client = MagicMock()

    def get_resource(name: str, type: ResourceType) -> Resource:
        return connection

    mock_ctx = MagicMock(spec=ResourceContext)
    mock_ctx.get_resource = get_resource

    llm = WatsonxChatModelSetup(
        model=test_model,
        connection="watsonx",
        resource_context=mock_ctx,
        **kwargs,
    )
    llm.open()
    return llm


def test_watsonx_chat_carries_unknown_finish_reason_verbatim(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A finish reason outside the documented set is stored as received."""
    mock_model = MagicMock()
    mock_model.chat.return_value = _mock_chat_response(
        {"role": "assistant", "content": "hi"}, finish_reason="some_vendor_reason"
    )
    llm = _setup_llm(mock_model, monkeypatch)

    response = llm.chat([ChatMessage.of(role=MessageRole.USER, content="Hello!")])

    assert response.finish_reason == "some_vendor_reason"


def test_watsonx_chat_no_finish_reason_key_when_none(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A response with no finish reason yields no key and no error."""
    mock_model = MagicMock()
    mock_model.chat.return_value = _mock_chat_response(
        {"role": "assistant", "content": "hi"}, finish_reason=None
    )
    llm = _setup_llm(mock_model, monkeypatch)

    response = llm.chat([ChatMessage.of(role=MessageRole.USER, content="Hello!")])

    assert response.finish_reason is None


def test_watsonx_tool_call_response_mocked(monkeypatch: pytest.MonkeyPatch) -> None:
    """Test that tool call responses are converted to the framework format."""
    mock_model = MagicMock()
    mock_model.chat.return_value = _mock_chat_response(
        {
            "role": "assistant",
            "tool_calls": [
                {
                    "id": "call_abc123",
                    "type": "function",
                    "function": {"name": "add", "arguments": '{"a": 1, "b": 2}'},
                }
            ],
        }
    )
    monkeypatch.setattr(
        WatsonxChatModelConnection, "_get_model", lambda self, model: mock_model
    )

    connection = _fake_connection()
    response = connection.chat(
        [ChatMessage.of(MessageRole.USER, "What is 1 + 2?")],
        model=test_model,
    )

    assert len(response.tool_calls) == 1
    tool_call = response.tool_calls[0]
    assert tool_call.name == "add"
    assert tool_call.input == {"a": 1, "b": 2}
    assert tool_call.call_id == "call_abc123"


def test_chat_retries_transient_failures(monkeypatch: pytest.MonkeyPatch) -> None:
    """Transient HTTP failures are retried up to max_retries, then succeed."""
    import httpx
    from ibm_watsonx_ai.wml_client_error import ApiRequestFailure

    request = httpx.Request("POST", "https://test.invalid/ml/v1/text/chat")
    rate_limited = ApiRequestFailure(
        "rate limited",
        httpx.Response(
            429,
            text="too many requests",
            headers={"Retry-After": "5"},
            request=request,
        ),
    )
    mock_model = MagicMock()
    mock_model.chat.side_effect = [
        rate_limited,
        rate_limited,
        _mock_chat_response({"role": "assistant", "content": "Recovered!"}),
    ]
    monkeypatch.setattr(
        WatsonxChatModelConnection, "_get_model", lambda self, model: mock_model
    )
    sleep = MagicMock()
    monkeypatch.setattr(
        "flink_agents.integrations.chat_models.watsonx.watsonx_chat_model.time.sleep",
        sleep,
    )

    connection = _fake_connection(max_retries=3)
    response = connection.chat(
        [ChatMessage.of(MessageRole.USER, "Hello!")], model=test_model
    )

    assert response.text == "Recovered!"
    assert mock_model.chat.call_count == 3
    assert [call.args[0] for call in sleep.call_args_list] == [5, 5]

    mock_model.chat.side_effect = [rate_limited]
    mock_model.chat.reset_mock()
    sleep.reset_mock()
    with pytest.raises(ApiRequestFailure):
        _fake_connection(max_retries="0").chat(
            [ChatMessage.of(MessageRole.USER, "Hello!")], model=test_model
        )
    assert mock_model.chat.call_count == 1
    sleep.assert_not_called()

    # Non-retryable failures propagate immediately.
    unauthorized = ApiRequestFailure(
        "bad key", httpx.Response(401, text="unauthorized", request=request)
    )
    mock_model.chat.side_effect = [unauthorized]
    mock_model.chat.reset_mock()
    with pytest.raises(ApiRequestFailure):
        connection.chat([ChatMessage.of(MessageRole.USER, "Hello!")], model=test_model)
    assert mock_model.chat.call_count == 1


def test_connection_close() -> None:
    """close() releases the HTTP client and cached models without errors."""
    connection = _fake_connection()
    connection.close()  # closing before any request is a no-op

    connection._http_client = MagicMock()
    http_client = connection._http_client
    connection.close()
    http_client.close.assert_called_once()
    assert connection._http_client is None
    assert connection._models == {}


def test_parse_tool_arguments_messy_formats() -> None:
    """Tool arguments in messy model-emitted formats are parsed into a dict."""
    from flink_agents.integrations.chat_models.watsonx.watsonx_chat_model import (
        _parse_tool_arguments,
    )

    assert _parse_tool_arguments('{"a": 1, "b": 2}') == {"a": 1, "b": 2}
    # double-encoded JSON string
    assert _parse_tool_arguments('"{\\"a\\": 1}"') == {"a": 1}
    # single-quoted / Python-literal style dict
    assert _parse_tool_arguments("{'a': 17, 'b': 25}") == {"a": 17, "b": 25}
    # already a dict
    assert _parse_tool_arguments({"a": 1}) == {"a": 1}
    # missing or empty -> empty dict
    assert _parse_tool_arguments(None) == {}
    assert _parse_tool_arguments("") == {}
    # garbage -> descriptive error carrying the raw value
    with pytest.raises(TypeError, match="not json at all"):
        _parse_tool_arguments("not json at all")


def test_convert_to_watsonx_messages_round_trip() -> None:
    """Test conversion of assistant tool calls and tool results to watsonx format."""
    messages = [
        ChatMessage.of(MessageRole.SYSTEM, "You are helpful."),
        ChatMessage.of(MessageRole.USER, "What is 1 + 2?"),
        ChatMessage.assistant(
            [ToolCallBlock(call_id="call_abc123", name="add", input={"a": 1, "b": 2})]
        ),
        ChatMessage.tool(
            ToolResultBlock(
                call_id="call_abc123",
                blocks=[TextBlock(text="3")],
            )
        ),
    ]

    converted = convert_to_watsonx_messages(messages)

    assert converted[0] == {"role": "system", "content": "You are helpful."}
    assert converted[1] == {"role": "user", "content": "What is 1 + 2?"}
    assert converted[2] == {
        "role": "assistant",
        "tool_calls": [
            {
                "id": "call_abc123",
                "type": "function",
                "function": {"name": "add", "arguments": '{"a": 1, "b": 2}'},
            }
        ],
    }
    assert converted[3] == {
        "role": "tool",
        "content": "3",
        "tool_call_id": "call_abc123",
    }


def test_configuration_contract() -> None:
    """Validate required connection fields, scoping, timeout, and defaults."""
    with pytest.raises(ValueError, match="url"):
        WatsonxChatModelConnection()

    with pytest.raises(ValueError, match="credentials"):
        WatsonxChatModelConnection(url="https://us-south.ml.cloud.ibm.com")

    with pytest.raises(ValueError, match="project or space"):
        WatsonxChatModelConnection(
            url="https://us-south.ml.cloud.ibm.com",
            api_key="fake-key",
        )

    connection = WatsonxChatModelConnection(
        url=" https://us-south.ml.cloud.ibm.com ",
        api_key=" fake-key ",
        space_id=" fake-space ",
    )

    assert connection.url == "https://us-south.ml.cloud.ibm.com"
    assert connection.api_key == "fake-key"
    assert connection.project_id is None
    assert connection.space_id == "fake-space"

    with pytest.raises(ValueError, match=r"cannot both be provided.*exactly one"):
        WatsonxChatModelConnection(
            url="https://us-south.ml.cloud.ibm.com",
            api_key="fake-key",
            project_id="fake-project",
            space_id="fake-space",
        )

    with pytest.raises(ValueError, match=r"api_key and token.*exactly one"):
        WatsonxChatModelConnection(
            url=" https://us-south.ml.cloud.ibm.com ",
            api_key=" fake-key ",
            token=" fake-token ",
            project_id=" fake-project ",
        )

    for request_timeout in (0, -1, float("nan"), float("inf")):
        with pytest.raises(ValueError, match="request_timeout"):
            _fake_connection(request_timeout=request_timeout)

    assert connection.request_timeout == 120.0
    assert connection.max_retries == 3
    assert (
        WatsonxConnectionConfiguration.RESOURCE_NAME
        == ResourceName.ChatModel.WATSONX_CONNECTION
    )
    assert (
        WatsonxSetupConfiguration.RESOURCE_NAME == ResourceName.ChatModel.WATSONX_SETUP
    )
    setup = WatsonxChatModelSetup(connection="conn")
    assert setup.model_kwargs == {"model": DEFAULT_MODEL, "extract_reasoning": False}
    assert WatsonxChatModelSetup(connection="conn", model=None).model == DEFAULT_MODEL
    setup.additional_kwargs["seed"] = 42
    assert WatsonxChatModelSetup(connection="conn").additional_kwargs == {}


@pytest.mark.parametrize("key", ["model_id", "project_id", "space_id"])
def test_setup_and_connection_reject_reserved_ids(key: str) -> None:
    with pytest.raises(ValueError, match=key):
        WatsonxChatModelSetup(connection="conn", additional_kwargs={key: "override"})
    with pytest.raises(ValueError, match=key):
        _fake_connection().chat(
            [ChatMessage.user("Hello!")], model=test_model, **{key: "override"}
        )


def test_environment_resolution_reaches_sdk(monkeypatch: pytest.MonkeyPatch) -> None:
    """Explicit values win independently and blank values use their environment."""
    monkeypatch.setenv("WATSONX_URL", " https://env.invalid ")
    monkeypatch.setenv("WATSONX_TOKEN", " env-token ")
    monkeypatch.setenv("WATSONX_SPACE_ID", " env-space ")
    credentials = create_autospec(watsonx_chat_model.Credentials)
    client = create_autospec(watsonx_chat_model.APIClient)
    http_client = create_autospec(watsonx_chat_model.httpx.Client)
    monkeypatch.setattr(watsonx_chat_model, "Credentials", credentials)
    monkeypatch.setattr(watsonx_chat_model, "APIClient", client)
    monkeypatch.setattr(watsonx_chat_model.httpx, "Client", http_client)
    connection = WatsonxChatModelConnection(
        url=" ",
        token=" explicit-token ",
        request_timeout="2.5",
    )
    assert connection.client is client.return_value
    credentials.assert_called_once_with(
        url="https://env.invalid", token="explicit-token"
    )
    http_client.assert_called_once_with(timeout=2.5)
    client.assert_called_once_with(
        credentials=credentials.return_value,
        project_id=None,
        space_id="env-space",
        httpx_client=http_client.return_value,
    )

    with pytest.raises(ValidationError, match="api_key and token") as error:
        WatsonxChatModelConnection.model_validate({"api_key": "explicit-key"})
    assert "explicit-key" not in error.value.json()
    assert "env-token" not in error.value.json()
    with pytest.raises(ValueError, match="project and space"):
        WatsonxConnectionConfiguration.from_arguments(
            {"project_id": "explicit-project"}
        )


def test_slash_only_endpoint(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("WATSONX_URL", "https://env.invalid")
    with pytest.raises(ValueError, match="url"):
        _fake_connection(url=" / ")
    monkeypatch.setenv("WATSONX_URL", " /// ")
    with pytest.raises(ValueError, match="url"):
        _fake_connection(url=None)


@pytest.mark.parametrize("value", [-1, 2_147_483_648, 1.0, True, None])
def test_invalid_max_retries(value: Any) -> None:
    with pytest.raises(ValueError, match="max_retries"):
        _fake_connection(max_retries=value)


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("model", " "),
        ("temperature", -0.1),
        ("temperature", 2.1),
        ("temperature", float("nan")),
        ("max_completion_tokens", -1),
        ("max_completion_tokens", 2_147_483_648),
        ("max_completion_tokens", True),
        ("max_completion_tokens", 1.0),
        ("extract_reasoning", "yes"),
        ("extract_reasoning", None),
    ],
)
def test_invalid_setup_and_request_options(key: str, value: Any) -> None:
    """All three sources of a named option use the same constraints."""
    arguments = {key: value}
    with pytest.raises(ValueError, match=key):
        WatsonxChatModelSetup(connection="conn", **arguments)
    with pytest.raises(ValueError, match=key):
        WatsonxChatModelSetup(connection="conn", additional_kwargs=arguments)
    setup = WatsonxChatModelSetup(connection="conn")
    setup._resolved_connection = MagicMock()
    with pytest.raises(ValueError, match=key):
        setup.chat([ChatMessage.user("hello")], tools=[], **arguments)
    setup._resolved_connection.chat.assert_not_called()


@pytest.mark.parametrize("extras", [None, [], {1: "value"}, {"additional_kwargs": {}}])
def test_invalid_additional_kwargs(extras: Any) -> None:
    with pytest.raises(ValueError, match="additional_kwargs"):
        WatsonxChatModelSetup(connection="conn", additional_kwargs=extras)


@pytest.mark.parametrize("extras", [None, {}, {"top_p": 0.5}])
def test_additional_kwargs_are_only_for_initialization(extras: Any) -> None:
    messages = [ChatMessage.user("hello")]
    setup = WatsonxChatModelSetup(connection="conn")
    setup._resolved_connection = MagicMock()
    with pytest.raises(ValueError, match="additional_kwargs"):
        setup.chat(messages, tools=[], additional_kwargs=extras)
    setup._resolved_connection.chat.assert_not_called()


def test_extra_parameters_are_forwarded_without_renaming(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    model = MagicMock()
    model.chat.return_value = _mock_chat_response(
        {"role": "assistant", "content": "ok"}
    )
    setup = _setup_llm(model, monkeypatch, additional_kwargs={"max_tokens": 5})
    messages = [ChatMessage.user("hello")]
    setup.chat(messages, max_tokens=10)
    assert model.chat.call_args.kwargs["params"] == {"max_tokens": 10}
    setup.chat(messages)
    assert model.chat.call_args.kwargs["params"] == {"max_tokens": 5}


def test_model_conversion_and_default() -> None:
    setup = WatsonxChatModelSetup(connection="conn", model=42)
    assert setup.model == "42"
    setup._resolved_connection = MagicMock()
    setup.chat([ChatMessage.user("hello")], tools=[], model=7)
    assert setup._resolved_connection.chat.call_args.kwargs["model"] == "7"

    setup = WatsonxChatModelSetup(
        connection="conn", model="custom", additional_kwargs={"model": None}
    )
    assert setup.model == DEFAULT_MODEL


def test_unknown_constructor_options() -> None:
    with pytest.raises(ValueError, match="max_tokens"):
        WatsonxChatModelSetup(connection="conn", max_tokens=5)
    with pytest.raises(ValueError, match="max_retry"):
        _fake_connection(max_retry=2)
    with pytest.raises(ValueError, match="max_token"):
        WatsonxChatModelSetup(connection="conn", max_token=32)


@pytest.mark.parametrize("flag", [True, False, "false"])
def test_direct_connection_extracts_reasoning_only_for_boolean_true(
    flag: bool | str,
) -> None:
    content = "<think>reason</think>answer"
    model = MagicMock()
    model.chat.return_value = _mock_chat_response(
        {"role": "assistant", "content": content}
    )
    connection = _fake_connection()
    connection._models[test_model] = model

    response = connection.chat(
        [ChatMessage.user("hello")], model=test_model, extract_reasoning=flag
    )

    assert response.text == ("answer" if flag is True else content)
    assert model.chat.call_args.kwargs["params"] is None


def test_top_p_does_not_set_temperature(monkeypatch: pytest.MonkeyPatch) -> None:
    model = MagicMock()
    model.chat.return_value = _mock_chat_response(
        {"role": "assistant", "content": "ok"}
    )
    llm = _setup_llm(model, monkeypatch, additional_kwargs={"top_p": 0.6})
    llm.chat([ChatMessage.user("hello")])
    assert model.chat.call_args.kwargs["params"] == {"top_p": 0.6}


def test_merge_before_validation_and_forward_flat_parameters() -> None:
    """Convert the winning values and preserve provider-specific parameters."""
    extras = {
        "model": "override",
        "max_completion_tokens": "0",
        "temperature": "0",
        "extract_reasoning": "true",
        "seed": "7",
    }
    setup = WatsonxChatModelSetup(
        connection="conn",
        model=" ",
        max_completion_tokens=-1,
        temperature=5,
        extract_reasoning="invalid",
        additional_kwargs=extras,
    )
    assert setup.model_kwargs == {
        "model": "override",
        "temperature": 0.0,
        "max_completion_tokens": 0,
        "extract_reasoning": True,
        "seed": "7",
    }
    setup._resolved_connection = MagicMock()
    setup.chat(
        [ChatMessage.user("hello")],
        tools=[],
        temperature="2",
        max_completion_tokens="10",
    )
    params = setup._resolved_connection.chat.call_args.kwargs
    assert params == {
        **setup.model_kwargs,
        "tools": [],
        "temperature": 2.0,
        "max_completion_tokens": 10,
    }
    assert extras["temperature"] == "0"


def test_additional_kwargs_can_clear_optional_parameters() -> None:
    setup = WatsonxChatModelSetup(
        connection="conn",
        temperature=0.5,
        max_completion_tokens=20,
        additional_kwargs={"temperature": None, "max_completion_tokens": None},
    )
    assert setup.model_kwargs == {"model": DEFAULT_MODEL, "extract_reasoning": False}
    with pytest.raises(ValueError, match="model"):
        setup.chat([], model=None)


def test_request_overrides_are_isolated(monkeypatch: pytest.MonkeyPatch) -> None:
    """Null clears a value for one call. A map replaces its whole setup value."""
    model = MagicMock()
    content = "<think>reason</think>answer"
    model.chat.return_value = _mock_chat_response(
        {"role": "assistant", "content": content}
    )
    extras = {
        "stop": ["end"],
        "top_p": 0.4,
        "response_format": {"type": "text", "other": 1},
    }
    llm = _setup_llm(
        model,
        monkeypatch,
        temperature="0",
        max_completion_tokens="2147483647",
        extract_reasoning="true",
        additional_kwargs=extras,
    )
    messages = [ChatMessage.user("Hello!")]
    first = llm.chat(
        messages,
        temperature=None,
        max_completion_tokens=None,
        extract_reasoning="false",
        response_format={"type": "json_object"},
    )
    assert first.text == content
    params = model.chat.call_args.kwargs["params"]
    assert params == {
        "stop": ["end"],
        "top_p": 0.4,
        "response_format": {"type": "json_object"},
    }

    llm.chat(messages, max_completion_tokens="0", temperature="2")
    params = model.chat.call_args.kwargs["params"]
    assert params["max_completion_tokens"] == 0
    assert params["temperature"] == 2.0

    assert llm.chat(messages).text == "answer"
    assert model.chat.call_args.kwargs["params"] == {
        "temperature": 0.0,
        "max_completion_tokens": 2_147_483_647,
        "stop": ["end"],
        "top_p": 0.4,
        "response_format": {"type": "text", "other": 1},
    }
