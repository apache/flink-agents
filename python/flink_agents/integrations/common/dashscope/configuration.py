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
from typing import Any

from flink_agents.api.configuration import NumericRange
from flink_agents.api.resource_option import ResourceOption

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


def validate_connection_strings(arguments: Mapping[str, Any]) -> None:
    """Reject non-string credentials and gateway settings before option conversion."""
    for option in (API_KEY_OPTION, REGION_OPTION, WORKSPACE_OPTION, BASE_URL_OPTION):
        key = option.get_key()
        value = arguments.get(key)
        if value is not None and not isinstance(value, str):
            msg = f"{key}: expected a string"
            raise ValueError(msg)


def merge_model_kwargs(
    explicit_fields: Mapping[str, Any],
    additional_kwargs: Mapping[str, Any],
) -> dict[str, Any]:
    """Merge non-None explicit setup fields with ``additional_kwargs`` overrides."""
    return {
        **{key: value for key, value in explicit_fields.items() if value is not None},
        **additional_kwargs,
    }
