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
#  limitations under the License.
#################################################################################
"""Integration configuration validation never echoes user-provided values."""

from collections.abc import Callable
from typing import Any

import pytest
from pydantic import ValidationError

from flink_agents.api.decision_models.decision_model import _validate_request_params
from flink_agents.api.media.media_job import validate_positive_seconds
from flink_agents.integrations.chat_models.anthropic.anthropic_chat_model import (
    AnthropicConnectionConfiguration,
)
from flink_agents.integrations.chat_models.dashscope_chat_model import (
    DashScopeSetupConfiguration,
)
from flink_agents.integrations.chat_models.watsonx.watsonx_chat_model import (
    WatsonxConnectionConfiguration,
    _WatsonxRequestOptions,
)
from flink_agents.integrations.common.dashscope.configuration import (
    DashScopeClientConfiguration,
)
from flink_agents.integrations.common.dashscope.utils import split_request_options
from flink_agents.integrations.decision_models.openai_decision_model import (
    OpenAIDecisionConnectionConfiguration,
)
from flink_agents.integrations.decision_models.typesafe_decision_model import (
    TypeSafeDecisionConnectionConfiguration,
    _validate_retry_policy,
)
from flink_agents.integrations.embedding_models.dashscope_embedding_model import (
    DashScopeEmbeddingConnectionConfiguration,
    DashScopeEmbeddingModelSetup,
    DashScopeEmbeddingSetupConfiguration,
)
from flink_agents.integrations.embedding_models.local.ollama_embedding_model import (
    OllamaEmbeddingConnectionConfiguration,
    OllamaEmbeddingSetupConfiguration,
)
from flink_agents.integrations.embedding_models.openai_embedding_model import (
    OpenAIEmbeddingConnectionConfiguration,
    OpenAIEmbeddingSetupConfiguration,
)
from flink_agents.integrations.mcp.mcp import (
    MCPServer,
    MCPServerConfiguration,
)

SECRET = "{{SECRET_2v8k1q9m}}"


def _value_error(call: Callable[[], Any]) -> ValidationError | ValueError:
    with pytest.raises((ValidationError, ValueError)) as caught:
        call()
    return caught.value


def _assert_validation_value_free(
    error: BaseException, key: str, detail: str = ""
) -> None:
    assert isinstance(error, ValidationError)
    assert SECRET not in str(error)
    assert SECRET not in repr(error.errors())
    assert SECRET not in error.json()
    assert error.__cause__ is None
    assert error.__context__ is None
    assert key in str(error)
    if detail:
        assert detail.lower() in str(error).lower()
    for item in error.errors():
        assert item.get("input") is None


def _assert_plain_value_free(error: BaseException, key: str) -> None:
    assert isinstance(error, ValueError)
    assert SECRET not in str(error)
    assert error.__cause__ is None
    assert error.__context__ is None
    assert key in str(error)


def _assert_either_value_free(error: BaseException, key: str, detail: str = "") -> None:
    if isinstance(error, ValidationError):
        _assert_validation_value_free(error, key, detail)
        return
    _assert_plain_value_free(error, key)


@pytest.mark.parametrize(
    ("configuration", "arguments", "key", "detail"),
    [
        (
            OpenAIEmbeddingConnectionConfiguration,
            {"api_key": SECRET, "max_retries": SECRET},
            "max_retries",
            "integer",
        ),
        (
            OpenAIEmbeddingConnectionConfiguration,
            {"api_key": SECRET, "default_headers": SECRET},
            "default_headers",
            "dictionary",
        ),
        (
            OpenAIEmbeddingConnectionConfiguration,
            {"api_key": SECRET, "api_keey": SECRET},
            "api_keey",
            "Unknown resource parameter: api_keey",
        ),
        (
            OpenAIEmbeddingSetupConfiguration,
            {
                "connection": "conn",
                "model": "m",
                "additional_kwargs": {"dimensions": SECRET},
            },
            "dimensions",
            "integer",
        ),
        (
            OpenAIEmbeddingSetupConfiguration,
            {
                "connection": "conn",
                "model": "m",
                "additional_kwargs": {"dimensions": {"nested": SECRET}},
            },
            "dimensions",
            "integer",
        ),
        (
            DashScopeEmbeddingConnectionConfiguration,
            {"api_key": SECRET, "max_retries": SECRET},
            "max_retries",
            "integer",
        ),
        (
            DashScopeEmbeddingConnectionConfiguration,
            {"api_key": SECRET, "unknown": SECRET},
            "unknown",
            "Unknown resource parameter: unknown",
        ),
        (
            DashScopeEmbeddingSetupConfiguration,
            {
                "connection": "conn",
                "additional_kwargs": {"text_type": {"nested": SECRET}},
            },
            "text_type",
            "string",
        ),
        (
            DashScopeEmbeddingSetupConfiguration,
            {
                "connection": "conn",
                "additional_kwargs": {"text_type": SECRET},
            },
            "text_type",
            "expected one of [query, document]",
        ),
        (
            OllamaEmbeddingConnectionConfiguration,
            {"host": "http://localhost", "timeout": SECRET},
            "timeout",
            "number",
        ),
        (
            OllamaEmbeddingSetupConfiguration,
            {
                "connection": "conn",
                "additional_kwargs": {"model": {"nested": SECRET}},
            },
            "model",
            "string",
        ),
        (
            AnthropicConnectionConfiguration,
            {"api_key": SECRET, "max_retries": SECRET},
            "max_retries",
            "integer",
        ),
        (
            AnthropicConnectionConfiguration,
            {"api_key": SECRET, "api_keey": SECRET},
            "api_keey",
            "Unknown resource parameter: api_keey",
        ),
        (
            WatsonxConnectionConfiguration,
            {
                "url": "https://example.test",
                "api_key": SECRET,
                "project_id": "project",
                "max_retries": SECRET,
            },
            "max_retries",
            "integer",
        ),
        (
            OpenAIDecisionConnectionConfiguration,
            {"api_key": SECRET, "base_url": " "},
            "base_url",
            "string",
        ),
        (
            OpenAIDecisionConnectionConfiguration,
            {"api_key": SECRET, "unknown": SECRET},
            "unknown",
            "Unknown resource parameter: unknown",
        ),
        (
            TypeSafeDecisionConnectionConfiguration,
            {"api_key": SECRET, "timeout": SECRET},
            "timeout",
            "number",
        ),
        (
            DashScopeClientConfiguration,
            {"api_key": SECRET, "max_retries": SECRET},
            "max_retries",
            "integer",
        ),
        (
            MCPServerConfiguration,
            {"endpoint": "http://localhost/mcp", "api_keey": SECRET},
            "api_keey",
            "Unknown resource parameter: api_keey",
        ),
    ],
)
def test_configuration_validation_hides_values(
    configuration: type,
    arguments: dict[str, Any],
    key: str,
    detail: str,
) -> None:
    error = _value_error(lambda: configuration.from_arguments(arguments))
    _assert_either_value_free(error, key, detail)


@pytest.mark.parametrize(
    ("configuration", "arguments", "key"),
    [
        (
            OpenAIEmbeddingConnectionConfiguration,
            {"api_key": SECRET, "default_headers": {"X-Key": {"nested": SECRET}}},
            "default_headers",
        ),
        (
            OpenAIEmbeddingSetupConfiguration,
            {
                "connection": "conn",
                "model": "m",
                "additional_kwargs": {"input": SECRET},
            },
            "additional_kwargs",
        ),
        (
            OllamaEmbeddingConnectionConfiguration,
            {"host": "http://localhost", "timeout": SECRET},
            "timeout",
        ),
        (
            DashScopeEmbeddingSetupConfiguration,
            {
                "connection": "conn",
                "additional_kwargs": {"api_type": "multimodal", "text_type": "query"},
            },
            "text_type",
        ),
        (
            AnthropicConnectionConfiguration,
            {"api_key": SECRET, "default_headers": {"X-Key": SECRET + "\n"}},
            "default_headers",
        ),
        (
            MCPServerConfiguration,
            {"endpoint": "http://localhost/mcp", "headers": {"X-Key": SECRET + "\n"}},
            "headers",
        ),
    ],
)
def test_integration_specific_validators_hide_values(
    configuration: type,
    arguments: dict[str, Any],
    key: str,
) -> None:
    error = _value_error(lambda: configuration.from_arguments(arguments))
    _assert_plain_value_free(error, key)


def test_nested_maps_and_auth_errors_hide_values() -> None:
    auth_type = _value_error(
        lambda: MCPServer.model_validate(
            {
                "endpoint": "http://localhost/mcp",
                "headers": {"Authorization": SECRET},
                "auth": {"authType": SECRET},
            }
        )
    )
    assert isinstance(auth_type, ValidationError)
    assert SECRET not in str(auth_type)
    assert SECRET not in repr(auth_type.errors())
    assert SECRET not in auth_type.json()
    assert auth_type.__cause__ is None
    assert auth_type.__context__ is None
    assert "auth" in str(auth_type)

    factory = _value_error(
        lambda: MCPServer.model_validate(
            {
                "endpoint": "http://localhost/mcp",
                "auth": {"authType": "custom", "factory": SECRET},
            }
        )
    )
    assert isinstance(factory, ValidationError)
    assert SECRET not in str(factory)
    assert SECRET not in repr(factory.errors())
    assert SECRET not in factory.json()
    assert "<module>:<qualname>" in str(factory)

    nested_extra = _value_error(
        lambda: MCPServer.model_validate(
            {
                "endpoint": "http://localhost/mcp",
                "headers": {"X-Key": SECRET},
                "auth": {"authType": "bearer", "token": SECRET, "extra": SECRET},
            }
        )
    )
    assert isinstance(nested_extra, ValidationError)
    assert SECRET not in str(nested_extra)
    assert SECRET not in repr(nested_extra.errors())
    assert SECRET not in nested_extra.json()
    assert "extra" in str(nested_extra)


def test_per_call_overrides_hide_values() -> None:
    setup = OpenAIEmbeddingSetupConfiguration
    cases = (
        ({"dimensions": SECRET}, "dimensions"),
        ({"encoding_format": SECRET}, "encoding_format"),
        (
            {"additional_kwargs": {"dimensions": {"nested": SECRET}}},
            "dimensions",
        ),
        ({"api_keey": SECRET}, "api_keey"),
        ({"additional_kwargs": SECRET}, "additional_kwargs"),
    )
    for parameters, key in cases:
        error = _value_error(lambda params=parameters: setup._check_overrides(params))
        _assert_plain_value_free(error, key)

    watsonx_error = _value_error(
        lambda: _WatsonxRequestOptions.from_arguments({"temperature": SECRET})
    )
    _assert_validation_value_free(watsonx_error, "temperature", "number")

    dashscope_setup = DashScopeEmbeddingModelSetup(connection="dashscope")
    embed_error = _value_error(lambda: dashscope_setup.embed("text", dimension=SECRET))
    _assert_plain_value_free(embed_error, "dimension")

    for arguments, key in (
        ({"connection": "conn", "model": "m", "api_type": SECRET}, "api_type"),
        (
            {
                "connection": "conn",
                "model": "m",
                "additional_kwargs": {"task": SECRET},
            },
            "task",
        ),
    ):
        setup_error = _value_error(
            lambda values=arguments: DashScopeSetupConfiguration.from_arguments(values)
        )
        _assert_validation_value_free(setup_error, key, "expected one of")


def test_decision_request_params_and_retry_hide_values() -> None:
    request_error = _value_error(lambda: _validate_request_params(SECRET))
    _assert_validation_value_free(
        request_error, "Decision request parameters", "dictionary"
    )

    for params, detail in (
        ({"retry": {"max_retries": SECRET}}, "valid integer"),
        (
            {"retry": {"max_retries": 1, "unknown": SECRET}},
            "Unexpected keyword argument",
        ),
    ):
        retry_error = _value_error(lambda values=params: _validate_retry_policy(values))
        _assert_validation_value_free(retry_error, "retry", detail)
        assert any("retry" in detail["loc"] for detail in retry_error.errors())


def test_per_call_timeouts_hide_values_and_chains() -> None:
    timeout_error = _value_error(
        lambda: split_request_options({"timeout": SECRET}, default_timeout=60.0)
    )
    _assert_plain_value_free(timeout_error, "timeout")

    with pytest.raises(ValueError, match="greater than 0") as caught:
        validate_positive_seconds(-987654321.5, "request timeout")
    assert "987654321" not in str(caught.value)
    assert caught.value.__cause__ is None
    assert caught.value.__context__ is None
