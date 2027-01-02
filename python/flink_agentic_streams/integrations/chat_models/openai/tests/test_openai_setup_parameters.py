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
from typing import Any, List
from unittest.mock import MagicMock

import pytest
from openai import NOT_GIVEN
from openai.types.chat import ChatCompletion
from pydantic import ValidationError

from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.resource import Resource, ResourceType
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.integrations.chat_models.openai.openai_chat_model import (
    MAX_OPENAI_TIMEOUT_SECONDS,
    OpenAIChatModelConnection,
    OpenAIChatModelSetup,
)
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.tools.function_tool import FunctionTool


def add(a: int, b: int) -> int:
    """Calculate the sum of a and b."""
    return a + b


def delegate(task: str) -> str:
    """Hand a task to a sub-agent."""
    return task


def _recording_connection() -> OpenAIChatModelConnection:
    """A connection whose client records the request and answers "ok"."""
    conn = OpenAIChatModelConnection(
        api_key="test-key", api_base_url="http://localhost"
    )
    client = MagicMock()
    client.chat.completions.create.return_value = ChatCompletion.construct(
        id="chatcmpl-test",
        object="chat.completion",
        created=0,
        model="gpt-4o",
        choices=[
            {
                "index": 0,
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": "ok"},
            }
        ],
    )
    conn._client = client
    return conn


def _sent(conn: OpenAIChatModelConnection) -> dict:
    """The keyword arguments of the last request the connection sent."""
    return conn._client.chat.completions.create.call_args.kwargs


def _request(setup: OpenAIChatModelSetup) -> dict:
    """Send one chat with the setup's parameters and return the request kwargs."""
    conn = _recording_connection()
    conn.chat(
        [ChatMessage.user("hi")],
        tools=[FunctionTool(func=PythonFunction.from_callable(add))],
        **setup.model_kwargs,
    )
    return _sent(conn)


class _Context(ResourceContext):
    """Resolves the connection by type, every tool name to ``add`` and every
    sub-agent to ``delegate``.
    """

    def __init__(self, connection: OpenAIChatModelConnection | None = None) -> None:
        self._connection = connection

    def get_resource(self, name: str, resource_type: ResourceType) -> Resource:
        if resource_type == ResourceType.CHAT_MODEL_CONNECTION:
            return self._connection
        return FunctionTool(func=PythonFunction.from_callable(add))

    def get_subagent_tool(self, name: str) -> Tool:
        return FunctionTool(func=PythonFunction.from_callable(delegate))

    def generate_available_skills_prompt(self, *skill_names: str) -> str:
        return ""

    def get_skill_dirs(self, *skill_names: str) -> List[str]:
        return []


def _opened(**setup_args: Any) -> OpenAIChatModelSetup:
    """An opened setup whose connection is never called."""
    setup = OpenAIChatModelSetup(
        connection="conn", resource_context=_Context(), **setup_args
    )
    setup.open()
    return setup


def _opened_request(**setup_args: Any) -> dict:
    """Open a setup, send one chat through it and return the request kwargs."""
    return _call_request(setup_args)


def _call_request(setup_args: dict, **chat_args: Any) -> dict:
    """Open a setup, send one chat with ``chat_args`` and return the request kwargs."""
    conn = _recording_connection()
    setup = OpenAIChatModelSetup(
        connection="conn", resource_context=_Context(conn), **setup_args
    )
    setup.open()
    setup.chat([ChatMessage.user("hi")], **chat_args)
    return _sent(conn)


def test_strict_reaches_tool_definitions() -> None:
    request = _request(OpenAIChatModelSetup(connection="conn", strict=True))

    assert request["tools"][0]["function"]["strict"] is True
    assert "strict" not in request


@pytest.mark.parametrize(
    "effort", ["none", "minimal", "low", "medium", "high", "xhigh", "max"]
)
def test_reasoning_effort_reaches_request(effort: str) -> None:
    setup = OpenAIChatModelSetup(connection="conn", reasoning_effort=effort)

    request = _request(setup)

    assert request["reasoning_effort"] == effort


@pytest.mark.parametrize("effort", ["invalid", "None", ""])
def test_unknown_reasoning_effort_rejected(effort: str) -> None:
    with pytest.raises(ValidationError, match="reasoning_effort"):
        OpenAIChatModelSetup(connection="conn", reasoning_effort=effort)


def test_defaults_send_neither_parameter() -> None:
    request = _request(OpenAIChatModelSetup(connection="conn"))

    assert "reasoning_effort" not in request
    assert "strict" not in request
    assert request["tools"][0]["function"]["strict"] is False


def test_max_completion_tokens_reaches_request() -> None:
    setup = OpenAIChatModelSetup(connection="conn", max_completion_tokens=256)

    request = _request(setup)

    assert request["max_completion_tokens"] == 256
    assert "max_tokens" not in request


def test_max_tokens_rejected() -> None:
    with pytest.raises(ValidationError, match="max_tokens"):
        OpenAIChatModelSetup(connection="conn", max_tokens=256)


def test_default_model_with_tool_sends_none() -> None:
    request = _opened_request(tools=["add"])

    assert request["model"] == "gpt-6-luna"
    assert len(request["tools"]) == 1
    assert request["reasoning_effort"] == "none"


@pytest.mark.parametrize("model", ["gpt-6-luna", "gpt-6-sol"])
def test_known_model_with_tool_sends_none(model: str) -> None:
    request = _opened_request(model=model, tools=["add"])

    assert request["reasoning_effort"] == "none"


def test_skill_and_subagent_tools_count() -> None:
    with_skill = _opened_request(skills=["my-skill"])
    with_subagent = _opened_request(subagents=["child"])

    assert len(with_skill["tools"]) == 1
    assert with_skill["reasoning_effort"] == "none"
    assert len(with_subagent["tools"]) == 1
    assert with_subagent["reasoning_effort"] == "none"


@pytest.mark.parametrize("model", ["gpt-6-luna", "gpt-6-sol"])
def test_no_default_without_tools(model: str) -> None:
    request = _opened_request(model=model)

    assert request["tools"] is NOT_GIVEN
    assert "reasoning_effort" not in request


@pytest.mark.parametrize(
    "model",
    [
        "gpt-6.2-astra",
        "gpt-6.2-sol",
        "gpt-6.1-sol",
        "gpt-6.1-terra",
        "gpt-6-astra",
        "gpt-5.6-luna",
        "gpt-5.5",
        "gpt-4o-mini",
    ],
)
def test_no_default_for_other_models(model: str) -> None:
    request = _opened_request(model=model, tools=["add"])

    assert len(request["tools"]) == 1
    assert "reasoning_effort" not in request


@pytest.mark.parametrize("effort", ["low", "medium", "high"])
def test_configured_reasoning_effort_kept(effort: str) -> None:
    request = _opened_request(tools=["add"], reasoning_effort=effort)

    assert request["reasoning_effort"] == effort


def test_reasoning_effort_in_additional_kwargs_kept() -> None:
    setup = _opened(tools=["add"], additional_kwargs={"reasoning_effort": "high"})

    assert setup.model_kwargs["reasoning_effort"] == "high"
    assert (
        _opened_request(tools=["add"], additional_kwargs={"reasoning_effort": "high"})[
            "reasoning_effort"
        ]
        == "high"
    )


def test_no_default_before_open() -> None:
    setup = OpenAIChatModelSetup(connection="conn", tools=["add"])

    assert "reasoning_effort" not in setup.model_kwargs


def test_default_stays_out_of_the_dump() -> None:
    setup = _opened(tools=["add"])

    assert "reasoning_effort" not in setup.model_kwargs
    assert setup.reasoning_effort is None
    assert setup.model_dump()["reasoning_effort"] is None
    assert _opened_request(tools=["add"])["reasoning_effort"] == "none"


def test_call_model_outside_the_list_gets_no_default() -> None:
    request = _call_request({"tools": ["add"]}, model="gpt-6.2-sol")

    assert request["model"] == "gpt-6.2-sol"
    assert len(request["tools"]) == 1
    assert "reasoning_effort" not in request


def test_call_model_in_the_list_gets_none() -> None:
    request = _call_request(
        {"model": "gpt-4o-mini", "tools": ["add"]}, model="gpt-6-luna"
    )

    assert request["model"] == "gpt-6-luna"
    assert request["reasoning_effort"] == "none"


def test_call_reasoning_effort_kept() -> None:
    request = _call_request({"tools": ["add"]}, reasoning_effort="low")

    assert request["reasoning_effort"] == "low"


def test_call_tools_decide() -> None:
    add_tool = FunctionTool(func=PythonFunction.from_callable(add))
    tools_given = _call_request({}, tools=[add_tool])
    no_tools = _call_request({"tools": ["add"]}, tools=[])

    assert len(tools_given["tools"]) == 1
    assert tools_given["reasoning_effort"] == "none"
    assert no_tools["tools"] is NOT_GIVEN
    assert "reasoning_effort" not in no_tools


@pytest.mark.parametrize("kwargs", [{}, {"temperature": None}])
def test_unset_temperature_is_omitted(kwargs: dict) -> None:
    request = _request(OpenAIChatModelSetup(connection="conn", **kwargs))

    assert "temperature" not in request


@pytest.mark.parametrize(
    ("kwargs", "expected"),
    [
        ({"temperature": 0.0}, 0.0),
        ({"temperature": 0.3}, 0.3),
        ({"temperature": 2.0}, 2.0),
        ({"additional_kwargs": {"temperature": 0.0}}, 0.0),
        ({"temperature": 0.3, "additional_kwargs": {"temperature": 0.7}}, 0.7),
    ],
)
def test_explicit_temperature_reaches_request(kwargs: dict, expected: float) -> None:
    request = _request(
        OpenAIChatModelSetup(connection="conn", model="gpt-6-luna", **kwargs)
    )

    assert request["temperature"] == expected


@pytest.mark.parametrize("temperature", [-0.1, 2.1])
def test_invalid_temperature_is_rejected(temperature: float) -> None:
    with pytest.raises(ValidationError, match="temperature"):
        OpenAIChatModelSetup(connection="conn", temperature=temperature)


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("temperature", float("nan")),
        ("max_completion_tokens", 2**31),
        ("max_completion_tokens", 1.5),
        ("top_p", -0.1),
        ("top_p", 1.1),
        ("top_p", True),
        ("top_p", float("nan")),
        ("parallel_tool_calls", "maybe"),
        ("store", "yes"),
        ("strict", 1),
        ("reasoning_effort", "invalid"),
        ("extra_headers", {"X-Route": 1}),
        ("extra_query", {1: "value"}),
        ("timeout", -1),
        ("model", " "),
    ],
)
def test_invalid_named_and_nested_parameters(key, value) -> None:
    for arguments in ({key: value}, {"additional_kwargs": {key: value}}):
        with pytest.raises(ValueError, match=key):
            OpenAIChatModelSetup(connection="conn", **arguments)


def test_named_overrides_and_extra_parameters_reach_sdk() -> None:
    extras = {
        "model": "other",
        "top_p": "0.7",
        "store": "true",
        "max_completion_tokens": "42",
        "seed": 7,
    }
    arguments = {"model": "initial", "additional_kwargs": extras}
    request = _call_request(arguments)
    assert request["model"] == "other"
    assert request["max_completion_tokens"] == 42
    assert request["top_p"] == 0.7
    assert request["store"] is True
    assert request["extra_body"] == {"seed": 7}
    assert "additional_kwargs" not in request
    assert (
        _call_request(arguments, max_completion_tokens=7)["max_completion_tokens"] == 7
    )
    assert _call_request(arguments, store=False)["store"] is False
    assert extras["max_completion_tokens"] == "42"


def test_setup_extras_select_default_model_before_call_overrides() -> None:
    extras = {"model": None, "metadata": {"tag": "setup"}}
    arguments = {"model": "other", "additional_kwargs": extras, "tools": ["add"]}
    request = _call_request(arguments, temperature="0.7")
    assert request["model"] == "gpt-6-luna"
    assert request["reasoning_effort"] == "none"
    assert request["temperature"] == 0.7
    assert request["extra_body"] == {"metadata": {"tag": "setup"}}
    assert "additional_kwargs" not in request


def test_call_overrides_use_the_same_constraints() -> None:
    with pytest.raises(ValueError, match="max_completion_tokens"):
        _call_request({}, max_completion_tokens=3.5)
    with pytest.raises(ValueError, match="timeout"):
        _call_request({}, timeout=MAX_OPENAI_TIMEOUT_SECONDS + 0.001)
    with pytest.raises(ValueError, match="extra_query"):
        _call_request({}, extra_query={"version": 1})
    assert _call_request({}, temperature="0")["temperature"] == 0.0


def test_call_overrides_apply_before_reasoning_default() -> None:
    request = _call_request(
        {"model": "other", "tools": ["add"]},
        model="gpt-6-luna",
        max_completion_tokens="12",
    )
    assert request["model"] == "gpt-6-luna"
    assert request["max_completion_tokens"] == 12
    assert request["reasoning_effort"] == "none"
    assert "additional_kwargs" not in request
    with pytest.raises(ValueError, match="model"):
        _call_request({}, model=None)


def test_openai_request_defaults_and_call_overrides() -> None:
    defaults = _opened_request()
    assert defaults["store"] is False
    assert "top_p" not in defaults
    assert "parallel_tool_calls" not in defaults
    arguments = {"tools": ["add"], "top_p": 0, "parallel_tool_calls": False}
    sent = _call_request(arguments)
    assert sent["top_p"] == 0.0
    assert sent["parallel_tool_calls"] is False
    sent = _call_request(arguments, top_p=1, parallel_tool_calls=True, store=True)
    assert sent["top_p"] == 1.0
    assert sent["parallel_tool_calls"] is True
    assert sent["store"] is True
    assert "parallel_tool_calls" not in _call_request(arguments, tools=[])
    with pytest.raises(ValueError, match="top_p"):
        _call_request(arguments, top_p=1.1)
    with pytest.raises(ValueError, match="parallel_tool_calls"):
        _call_request(arguments, tools=[], parallel_tool_calls="maybe")


def test_logprobs_are_only_available_as_provider_extras() -> None:
    for key in ("logprobs", "top_logprobs"):
        with pytest.raises(ValueError, match=key):
            OpenAIChatModelSetup(connection="conn", **{key: 1})
    sent = _call_request(
        {"additional_kwargs": {"top_logprobs": 1}}, logprobs=True, top_logprobs=3
    )
    assert sent["extra_body"] == {"logprobs": True, "top_logprobs": 3}


def test_audio_requested_in_additional_kwargs() -> None:
    """Audio requested in additional_kwargs comes back in the requested format."""
    conn = OpenAIChatModelConnection(
        api_key="test-key", api_base_url="http://localhost"
    )
    client = MagicMock()
    client.chat.completions.create.return_value = ChatCompletion.model_validate(
        {
            "id": "chatcmpl-test",
            "object": "chat.completion",
            "created": 0,
            "model": "gpt-4o-audio-preview",
            "choices": [
                {
                    "index": 0,
                    "finish_reason": "stop",
                    "message": {
                        "role": "assistant",
                        "content": None,
                        "audio": {
                            "id": "audio-1",
                            "data": "aGVsbG8=",
                            "expires_at": 4102444800,
                            "transcript": "Hello there",
                        },
                    },
                }
            ],
        }
    )
    conn._client = client
    setup = OpenAIChatModelSetup(
        connection="conn",
        resource_context=_Context(conn),
        model="gpt-4o-audio-preview",
        additional_kwargs={
            "modalities": ["text", "audio"],
            "audio": {"voice": "alloy", "format": "mp3"},
        },
    )
    setup.open()

    reply = setup.chat([ChatMessage.user("hi")]).message

    assert reply.text == "Hello there"
    assert reply.blocks[1].media_type == "audio/mpeg"
    assert _sent(conn)["extra_body"]["audio"]["format"] == "mp3"
