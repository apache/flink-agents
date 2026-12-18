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
"""Shared DashScope connection options and model configuration helpers."""

from collections.abc import Mapping
from typing import Any, ClassVar

from pydantic import ValidationError

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.configuration import NumericRange
from flink_agents.api.resource import Resource
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import experimental

DEFAULT_TIMEOUT = 60.0
DEFAULT_MAX_RETRIES = 0

# Bind these options on each configuration so its stability applies to the fields.
API_KEY_OPTION = ResourceOption(
    "api_key", str, description="DashScope API key. Defaults to DASHSCOPE_API_KEY."
)
TIMEOUT_OPTION = ResourceOption(
    "timeout",
    float,
    DEFAULT_TIMEOUT,
    constraint=NumericRange.greater_than(0.0),
    description="HTTP request timeout in seconds.",
)
MAX_RETRIES_OPTION = ResourceOption(
    "max_retries",
    int,
    DEFAULT_MAX_RETRIES,
    constraint=NumericRange.at_least(0),
    description="Maximum SDK retries per request.",
)
REGION_OPTION = ResourceOption("region", str, description="DashScope gateway region.")
WORKSPACE_OPTION = ResourceOption("workspace", str, description="Bailian workspace ID.")
BASE_URL_OPTION = ResourceOption(
    "base_url", str, description="Custom HTTP API root overriding the gateway URL."
)


# Messages of the shared ResourceConfiguration parsers that never contain the value.
_VALUE_FREE_PARSER_MESSAGES = frozenset(
    {
        "Expected an integer or a decimal integer string",
        "Expected true or false",
        "Expected a number",
    }
)


def without_values(exc: ValidationError) -> ValidationError:
    """Describe the first error by parameter and rule only; a value may be a secret."""
    error = exc.errors(include_input=False, include_url=False)[0]
    text = str(error.get("ctx", {}).get("error", error["msg"]))
    if error["loc"]:
        key = str(error["loc"][0])
        if error["type"] == "extra_forbidden":
            text = f"Unknown resource parameter: {key}"
        elif error["type"] == "missing":
            text = f"{key}: required option is missing"
        elif error["type"] != "value_error":
            # Pydantic's own type messages name the expected type, not the input.
            text = f"{key}: {error['msg']}"
        elif text in _VALUE_FREE_PARSER_MESSAGES:
            text = f"{key}: {text}"
        elif not text.startswith(f"{key}:"):
            # Other messages, such as int()'s, may quote the value.
            text = f"{key}: invalid value"
    # A model-level error (empty loc) carries a message that names no value.
    return ValidationError.from_exception_data(
        exc.title,
        [{"type": "value_error", "loc": (), "input": None, "ctx": {"error": text}}],
        hide_input=True,
    )


def validate_connection_strings(arguments: Mapping[str, Any]) -> None:
    """Reject non-string connection settings and a blank base URL before conversion."""
    for option in (API_KEY_OPTION, REGION_OPTION, WORKSPACE_OPTION, BASE_URL_OPTION):
        key = option.get_key()
        value = arguments.get(key)
        if value is not None and not isinstance(value, str):
            msg = f"{key}: expected a string"
            raise ValueError(msg)
    base_url = arguments.get(BASE_URL_OPTION.get_key())
    if base_url is not None and not base_url.strip():
        msg = "base_url must be a non-blank string."
        raise ValueError(msg)


@experimental(since=V1_0_0)
class DashScopeClientConfiguration(ResourceConfiguration):
    """Client options shared by media and rerank connections."""

    API_KEY: ClassVar[ResourceOption[str]] = API_KEY_OPTION
    TIMEOUT: ClassVar[ResourceOption[float]] = TIMEOUT_OPTION
    MAX_RETRIES: ClassVar[ResourceOption[int]] = MAX_RETRIES_OPTION
    REGION: ClassVar[ResourceOption[str]] = REGION_OPTION
    WORKSPACE: ClassVar[ResourceOption[str]] = WORKSPACE_OPTION
    BASE_URL: ClassVar[ResourceOption[str]] = BASE_URL_OPTION

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate credentials and gateway settings before conversion."""
        validate_connection_strings(arguments)
        super().__init__(arguments)


def merge_model_options(
    arguments: Mapping[str, Any], options: tuple[ResourceOption, ...]
) -> dict[str, Any]:
    """Apply named model overrides before validation and preserve provider extras."""
    merged = dict(arguments)
    raw = merged.get("additional_kwargs")
    if raw is None:
        merged.pop("additional_kwargs", None)
    elif isinstance(raw, Mapping):
        extras = dict(raw)
        if any(not isinstance(key, str) for key in extras):
            msg = "additional_kwargs: expected string keys"
            raise ValueError(msg)
        for option in options:
            key = option.get_key()
            if key in extras:
                merged[key] = extras.pop(key)
        merged["additional_kwargs"] = extras
    for option in options:
        key = option.get_key()
        value = merged.get(key)
        if (
            option.get_type() is str
            and value is not None
            and not isinstance(value, str)
        ):
            msg = f"{key}: expected a string"
            raise ValueError(msg)
    return merged


def merge_model_kwargs(
    explicit_fields: Mapping[str, Any],
    additional_kwargs: Mapping[str, Any],
) -> dict[str, Any]:
    """Merge non-None explicit setup fields with ``additional_kwargs`` overrides."""
    return {
        **{key: value for key, value in explicit_fields.items() if value is not None},
        **additional_kwargs,
    }


def model_kwargs(
    resource: Resource, options: tuple[ResourceOption, ...], extras: Mapping[str, Any]
) -> dict[str, Any]:
    """Forward only the model and its declared request options to the SDK."""
    keys = {"model", *(option.get_key() for option in options)}
    return merge_model_kwargs(resource.model_dump(include=keys), extras)
