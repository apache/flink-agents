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
"""Descriptor parsing and stability of built-in model options."""

from typing import get_args, get_type_hints
from unittest.mock import Mock

import pytest
from pydantic import ValidationError

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.resource import ResourceDescriptor, ResourceName
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental, Stable
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.resource_provider import PythonResourceProvider


@pytest.mark.parametrize(
    ("group", "name", "arguments"),
    [
        (ResourceName.DecisionModel, "OPENAI_CONNECTION", {}),
        (ResourceName.DecisionModel, "TYPESAFE_CONNECTION", {}),
        (ResourceName.ChatModel, "DASHSCOPE_CONNECTION", {}),
        (ResourceName.EmbeddingModel, "DASHSCOPE_CONNECTION", {}),
        (ResourceName.EmbeddingModel, "DASHSCOPE_SETUP", {"connection": "server"}),
        (ResourceName.MediaModel, "DASHSCOPE_CONNECTION", {}),
        (ResourceName.RerankModel, "DASHSCOPE_CONNECTION", {}),
        *[
            (group, name, {"connection": "server", "model": "test"})
            for group, name in [
                (ResourceName.DecisionModel, "OPENAI_SETUP"),
                (ResourceName.DecisionModel, "TYPESAFE_SETUP"),
                (ResourceName.MediaModel, "DASHSCOPE_SPEECH_SYNTHESIS_SETUP"),
                (ResourceName.MediaModel, "DASHSCOPE_TRANSCRIPTION_SETUP"),
                (ResourceName.MediaModel, "DASHSCOPE_IMAGE_GENERATION_SETUP"),
                (ResourceName.MediaModel, "DASHSCOPE_VIDEO_GENERATION_SETUP"),
                (ResourceName.RerankModel, "DASHSCOPE_SETUP"),
            ]
        ],
    ],
)
def test_resource_options_cover_constructor_and_match_runtime_defaults(
    group, name, arguments, monkeypatch
):
    monkeypatch.setenv("DASHSCOPE_API_KEY", "worker-key")
    path = getattr(group, name)
    descriptor = ResourceDescriptor(clazz=path, arguments=arguments)
    context = Mock(spec=ResourceContext)
    resource = PythonResourceProvider.get("test", descriptor).provide(
        context, AgentConfiguration()
    )
    assert resource.resource_context is context
    configuration = (
        descriptor.clazz._setup_configuration
        if "connection" in arguments
        else descriptor.clazz._configuration
    )
    assert path == configuration.RESOURCE_NAME
    stable = group in (ResourceName.ChatModel, ResourceName.EmbeddingModel)
    marker = (Stable if stable else Experimental)(since=V1_0_0)
    assert marker in get_args(get_type_hints(group, include_extras=True)[name])
    assert vars(configuration)["__flink_agents_stability__"] == marker

    options = {}
    for base in configuration.__mro__:
        for option in vars(base).values():
            if isinstance(option, ResourceOption):
                assert vars(base)["__flink_agents_stability__"] == marker
                assert option.get_description()
                options[option.get_key()] = option
    assert options.keys() == descriptor.clazz.model_fields.keys() - {"resource_context"}
    required = {key for key, option in options.items() if option.is_required()}
    assert required == arguments.keys()
    for key, option in options.items():
        expected = arguments.get(key, option.get_default_value())
        if name == "DASHSCOPE_CONNECTION" and key == "timeout":
            assert descriptor.clazz.model_fields[key].default == expected
        if name == "DASHSCOPE_CONNECTION" and key == "api_key":
            assert expected is None
            expected = "worker-key"
        assert getattr(resource, key) == expected
        if option.is_required():
            for invalid in (None, " ", 42):
                with pytest.raises(ValidationError, match=key):
                    descriptor.clazz(**{**arguments, key: invalid})


def test_dashscope_embedding_experimental_options():
    path = ResourceName.EmbeddingModel.DASHSCOPE_SETUP
    configuration = ResourceDescriptor(clazz=path).clazz._setup_configuration
    hints = get_type_hints(configuration, include_extras=True)
    marker = Experimental(since=V1_0_0)
    experimental_options = {
        name
        for name, hint in hints.items()
        if marker in get_args(hint)
        and isinstance(getattr(configuration, name), ResourceOption)
    }
    assert experimental_options == {"API_TYPE", "INSTRUCT"}


@pytest.mark.parametrize(
    ("path", "arguments"),
    [
        (ResourceName.ChatModel.DASHSCOPE_CONNECTION, {"base_url": " "}),
        (ResourceName.EmbeddingModel.DASHSCOPE_CONNECTION, {"base_url": " "}),
        (ResourceName.EmbeddingModel.DASHSCOPE_CONNECTION, {"request_timeout": 5}),
        (ResourceName.DecisionModel.OPENAI_CONNECTION, {"timeout": -1}),
        (ResourceName.DecisionModel.OPENAI_CONNECTION, {"max_retries": True}),
        (ResourceName.DecisionModel.OPENAI_CONNECTION, {"max_retries": -1}),
        (ResourceName.DecisionModel.TYPESAFE_CONNECTION, {"timeout": 0}),
        (ResourceName.DecisionModel.TYPESAFE_CONNECTION, {"base_url": " "}),
        (ResourceName.DecisionModel.TYPESAFE_CONNECTION, {"api_key": 123}),
        (ResourceName.MediaModel.DASHSCOPE_CONNECTION, {"base_url": " "}),
        (ResourceName.RerankModel.DASHSCOPE_CONNECTION, {"workspace": False}),
        (ResourceName.RerankModel.DASHSCOPE_CONNECTION, {"base_url": ""}),
        (ResourceName.MediaModel.DASHSCOPE_CONNECTION, {"timeout": True}),
        (ResourceName.MediaModel.DASHSCOPE_CONNECTION, {"timeout": None}),
        (ResourceName.MediaModel.DASHSCOPE_CONNECTION, {"region": 1}),
        (ResourceName.MediaModel.DASHSCOPE_CONNECTION, {"max_retries": -1}),
        (ResourceName.RerankModel.DASHSCOPE_CONNECTION, {"timeout": 0}),
        (ResourceName.RerankModel.DASHSCOPE_CONNECTION, {"model": "misplaced"}),
    ],
)
def test_connection_rejects_invalid_options(path, arguments):
    resource = ResourceDescriptor(clazz=path).clazz
    with pytest.raises(ValueError, match=next(iter(arguments))):
        resource(**arguments)


@pytest.mark.parametrize(
    "path",
    [
        ResourceName.DecisionModel.OPENAI_CONNECTION,
        ResourceName.DecisionModel.TYPESAFE_CONNECTION,
    ],
)
@pytest.mark.parametrize(
    ("field", "invalid"),
    [("base_url", " "), ("base_url", 42), ("api_key", ["test-key"])],
)
def test_decision_connection_errors_do_not_include_credentials(path, field, invalid):
    arguments = {"api_key": "test-key", field: invalid}
    descriptor = ResourceDescriptor(clazz=path, arguments=arguments)
    provider = PythonResourceProvider.get("test", descriptor)
    with pytest.raises(ValidationError, match=field) as error:
        provider.provide(Mock(spec=ResourceContext), AgentConfiguration())

    assert "test-key" not in str(error.value)
    assert "test-key" not in error.value.json()
    assert error.value.errors()[0]["loc"] == (field,)


@pytest.mark.parametrize(
    ("path", "key", "value"),
    [
        (ResourceName.MediaModel.DASHSCOPE_SPEECH_SYNTHESIS_SETUP, "voice", " "),
        (ResourceName.MediaModel.DASHSCOPE_SPEECH_SYNTHESIS_SETUP, "sample_rate", 0),
        (ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP, "speaker_count", False),
        (ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP, "channel_id", [True]),
        (ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP, "channel_id", [-1]),
        (ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP, "language_hints", [1]),
        (
            ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP,
            "video_media_roles",
            [" "],
        ),
        (ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP, "seed", -1),
        (ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP, "duration", 0),
        (ResourceName.RerankModel.DASHSCOPE_SETUP, "fps", float("inf")),
        (ResourceName.RerankModel.DASHSCOPE_SETUP, "top_n", 0),
        (ResourceName.RerankModel.DASHSCOPE_SETUP, "return_documents", "no"),
    ],
)
def test_dashscope_validates_named_options_and_overrides_identically(path, key, value):
    resource = ResourceDescriptor(clazz=path).clazz
    arguments = {"model": "test", "connection": "server"}
    configuration = resource._setup_configuration
    for options in ({key: value}, {"additional_kwargs": {key: value}}):
        with pytest.raises(ValueError, match=key):
            configuration.from_arguments({**arguments, **options})
        with pytest.raises(ValidationError, match=key):
            resource(**arguments, **options)


@pytest.mark.parametrize(
    "path",
    [
        ResourceName.MediaModel.DASHSCOPE_SPEECH_SYNTHESIS_SETUP,
        ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP,
        ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP,
        ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP,
        ResourceName.RerankModel.DASHSCOPE_SETUP,
    ],
)
def test_dashscope_setup_binds_effective_model(path):
    setup = ResourceDescriptor(clazz=path).clazz
    extras = {"model": "effective", "custom": 1}
    resource = setup(connection="server", additional_kwargs=extras)
    assert resource.model == "effective"
    assert resource.additional_kwargs == {"custom": 1}
    assert extras == {"model": "effective", "custom": 1}
    for invalid in (None, " ", 42):
        with pytest.raises(ValidationError, match="model"):
            setup(
                connection="server", model="valid", additional_kwargs={"model": invalid}
            )
