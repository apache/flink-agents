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
"""Ollama setup parsing and SDK forwarding without a running server."""

from unittest.mock import MagicMock

import pytest
from ollama import ChatResponse

from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.resource import ResourceType
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.skills import SkillSourceSpec
from flink_agents.integrations.chat_models.ollama_chat_model import (
    OllamaChatModelConnection,
    OllamaChatModelSetup,
    OllamaSetupConfiguration,
)


def test_separates_internal_skill_sources_from_provider_options():
    source = SkillSourceSpec(scheme="local", params={"path": "/skills"})
    arguments = {
        "connection": "server",
        "model": "llm",
        "skills_sources": [source.model_dump()],
    }
    with pytest.raises(ValueError, match="skills_sources"):
        OllamaSetupConfiguration.from_arguments(arguments)

    setup = OllamaChatModelSetup(**arguments)
    assert setup.skills_sources == [source]
    assert "skills_sources" not in setup.model_kwargs


def test_defaults_and_independent_extra_options():
    setup = OllamaChatModelSetup(connection="server", model="llm")
    assert setup.model_kwargs == {
        "model": "llm",
        "extract_reasoning": True,
    }
    assert OllamaChatModelSetup.model_fields["keep_alive"].default is None
    setup.additional_kwargs["seed"] = 1
    explicit_empty = OllamaChatModelSetup(
        connection="server", model="llm", additional_kwargs={}
    )
    independent_default = OllamaChatModelSetup(connection="server", model="llm")
    assert (
        explicit_empty.additional_kwargs == independent_default.additional_kwargs == {}
    )


@pytest.mark.parametrize(
    ("think", "keep_alive"),
    [
        (True, "10m"),
        (False, "10m"),
        ("low", "10m"),
        ("medium", "10m"),
        ("high", "10m"),
        (True, 0),
        (True, -1),
        (True, 2.5),
    ],
)
def test_common_and_provider_options_reach_sdk(think, keep_alive):
    connection = OllamaChatModelConnection(host="http://localhost:11434")
    client = MagicMock()
    client.chat.return_value = ChatResponse(
        message={"role": "assistant", "content": "answer"},
        done=True,
    )
    connection._OllamaChatModelConnection__client = client
    context = MagicMock(spec=ResourceContext)
    context.get_resource.return_value = connection
    overrides = {"model": "other", "temperature": 0.9, "seed": 7}
    setup = OllamaChatModelSetup(
        connection="server",
        model="llm",
        temperature=-1,
        num_ctx="4096",
        keep_alive=keep_alive,
        think=think,
        extract_reasoning=False,
        additional_kwargs=overrides,
        resource_context=context,
    )
    setup.open()
    setup.chat([ChatMessage.user("hello")])
    context.get_resource.assert_called_once_with(
        "server", ResourceType.CHAT_MODEL_CONNECTION
    )
    sent = client.chat.call_args.kwargs
    assert sent["model"] == setup.model == "other"
    assert sent["think"] == think
    assert sent["keep_alive"] == keep_alive
    assert sent["options"]["temperature"] == 0.9
    assert sent["options"]["num_ctx"] == 4096
    assert sent["options"]["seed"] == 7
    assert (
        not {"extract_reasoning", "think", "keep_alive", "model"}
        & sent["options"].keys()
    )
    assert setup.temperature == 0.9
    assert setup.additional_kwargs == {"seed": 7}
    assert overrides == {"model": "other", "temperature": 0.9, "seed": 7}


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("think", 1),
        ("think", "true"),
        ("think", "LOW"),
        ("think", "invalid"),
        ("extract_reasoning", None),
        ("temperature", -0.1),
        ("temperature", float("inf")),
        ("temperature", float("nan")),
        ("num_ctx", 0),
        ("num_ctx", 1.5),
        ("num_ctx", True),
        ("keep_alive", []),
        ("keep_alive", True),
        ("additional_kwargs", []),
        ("additional_kwargs", None),
        ("additional_kwargs", {1: "invalid"}),
        ("unknown", 1),
        ("model", " "),
        ("model", None),
        ("model", 42),
    ],
)
def test_invalid_options_fail_at_construction(key, value):
    arguments = {"connection": "server", "model": "llm", key: value}
    with pytest.raises(ValueError, match=key):
        OllamaSetupConfiguration.from_arguments(arguments)
    with pytest.raises(ValueError, match=key):
        OllamaChatModelSetup(**arguments)


@pytest.mark.parametrize("override", [False, True])
def test_zero_temperature_is_preserved(override):
    arguments = (
        {"additional_kwargs": {"temperature": 0}} if override else {"temperature": 0}
    )
    setup = OllamaChatModelSetup(connection="server", model="llm", **arguments)
    assert setup.model_kwargs["temperature"] == 0.0


@pytest.mark.parametrize(
    "parameters",
    [{}, {"temperature": None, "num_ctx": None, "think": None, "keep_alive": None}],
)
def test_unset_parameters_are_omitted_from_sdk(parameters):
    connection = OllamaChatModelConnection(host="http://localhost:11434")
    client = MagicMock()
    client.chat.return_value = ChatResponse(
        message={"role": "assistant", "content": "ok"}
    )
    connection._OllamaChatModelConnection__client = client
    setup = OllamaChatModelSetup(connection="server", model="llm", **parameters)
    connection.chat([ChatMessage.user("hello")], **setup.model_kwargs)
    sent = client.chat.call_args.kwargs
    assert sent["options"] == {}
    assert "think" not in sent
    assert "keep_alive" not in sent


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("temperature", -1),
        ("temperature", float("inf")),
        ("num_ctx", 0),
        ("num_ctx", 1.5),
        ("think", "invalid"),
        ("keep_alive", True),
        ("keep_alive", float("inf")),
        ("extract_reasoning", None),
        ("model", " "),
    ],
)
def test_invalid_overrides_are_validated(key, value):
    with pytest.raises(ValueError, match=key):
        OllamaChatModelSetup(
            connection="server", model="llm", additional_kwargs={key: value}
        )


def test_overrides_are_parsed_and_can_unset_defaults():
    setup = OllamaChatModelSetup(
        connection="server",
        model="llm",
        temperature=0.5,
        num_ctx=2048,
        think=True,
        additional_kwargs={
            "model": "other",
            "temperature": "1.5",
            "num_ctx": "4096",
            "think": None,
            "extract_reasoning": "false",
        },
    )
    assert setup.model_kwargs == {
        "model": "other",
        "temperature": 1.5,
        "num_ctx": 4096,
        "extract_reasoning": False,
    }
    assert setup.additional_kwargs == {}
    assert setup.think is None
    assert setup.num_ctx == 4096
    assert setup.model == "other"


@pytest.mark.parametrize("arguments", [{}, {"model": " "}, {"model": 42}])
def test_override_supplies_effective_model(arguments):
    setup = OllamaChatModelSetup(
        connection="server", additional_kwargs={"model": "effective"}, **arguments
    )
    assert setup.model == setup.model_kwargs["model"] == "effective"


def test_configuration_requires_model_and_preserves_common_options():
    assert OllamaSetupConfiguration.MODEL.is_required()
    with pytest.raises(ValueError, match="model"):
        OllamaChatModelSetup(connection="server")
    with pytest.raises(ValueError, match="model"):
        OllamaSetupConfiguration.from_arguments({"connection": "server"})
    configuration = OllamaSetupConfiguration.from_arguments(
        {"connection": "server", "model": "llm", "tools": ["search"], "think": False}
    )
    assert configuration.get(OllamaSetupConfiguration.TOOLS) == ["search"]
    assert configuration.get(OllamaSetupConfiguration.THINK) is False
