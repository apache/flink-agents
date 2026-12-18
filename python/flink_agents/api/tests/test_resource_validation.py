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
"""Resource parameter validation errors never echo user-provided values."""

from collections.abc import Callable
from datetime import timedelta
from enum import Enum
from typing import Any

import pytest
from pydantic import ConfigDict, ValidationError, field_validator, model_validator

from flink_agents.api.configuration import AllowedValues, NumericRange
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption

SECRET = "secret-sentinel-123"


class Mode(Enum):
    FAST = "quick"


class Options(ResourceConfiguration):
    API_KEY = ResourceOption("api_key", str, required=True)
    COUNT = ResourceOption("count", int, 2, constraint=NumericRange(1))
    RATIO = ResourceOption("ratio", float)
    ENABLED = ResourceOption("enabled", bool)
    MODE = ResourceOption("mode", Mode)
    TIMEOUT = ResourceOption("timeout", timedelta)
    HEADERS = ResourceOption("default_headers", dict)
    FORMAT = ResourceOption(
        "format", str, constraint=AllowedValues(("query", "document"))
    )


class ValidatedResource(Resource):
    model_config = ConfigDict(arbitrary_types_allowed=True, extra="forbid")

    @classmethod
    def resource_type(cls) -> ResourceType:
        return ResourceType.CHAT_MODEL

    api_key: str
    headers: dict[str, str] | None = None

    @field_validator("api_key")
    @classmethod
    def _check_api_key(cls, value: str) -> str:
        if not value.strip():
            msg = "api_key must not be blank"
            raise ValueError(msg)
        return value

    @model_validator(mode="after")
    def _check_headers(self) -> "ValidatedResource":
        if self.headers and "X-Secret" in self.headers:
            msg = f"headers contains invalid value {self.headers['X-Secret']}"
            raise ValueError(msg)
        return self


def _validation_error(call: Callable[[], Any]) -> ValidationError:
    with pytest.raises(ValidationError) as caught:
        call()
    return caught.value


def _assert_value_free(error: BaseException, key: str, detail: str = "") -> None:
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


@pytest.mark.parametrize(
    ("key", "value", "detail"),
    [
        ("count", SECRET, "expected an integer"),
        ("ratio", SECRET, "valid number"),
        ("enabled", SECRET, "true or false"),
        ("mode", SECRET, "expected one of [FAST]"),
        ("timeout", SECRET, "duration"),
        ("timeout", f"5 {SECRET}", "duration"),
        ("default_headers", SECRET, "dictionary"),
        ("format", SECRET, "expected one of [query, document]"),
    ],
)
def test_invalid_parameter_types_and_constraints_hide_values(
    key: str, value: Any, detail: str
) -> None:
    error = _validation_error(
        lambda: Options.from_arguments({"api_key": SECRET, key: value})
    )
    _assert_value_free(error, key, detail)


def test_numeric_constraint_violation_explains_rule_without_value() -> None:
    error = _validation_error(
        lambda: Options.from_arguments({"api_key": SECRET, "count": 0})
    )
    _assert_value_free(error, "count", "below minimum 1")


def test_missing_required_and_unknown_parameters_hide_values() -> None:
    missing = _validation_error(
        lambda: Options.from_arguments({"default_headers": {"X-Key": SECRET}})
    )
    _assert_value_free(missing, "api_key", "required option is missing")

    unknown = _validation_error(
        lambda: Options.from_arguments({"api_key": SECRET, "api_keey": SECRET})
    )
    _assert_value_free(unknown, "api_keey", "Unknown resource parameter: api_keey")
    assert unknown.errors()[0]["loc"] == ("api_keey",)


def test_multiple_errors_keep_parameter_names_without_values() -> None:
    error = _validation_error(
        lambda: Options.from_arguments({"count": SECRET, "api_keey": SECRET})
    )
    _assert_value_free(error, "count", "expected an integer")
    locations = [item["loc"] for item in error.errors()]
    assert ("count",) in locations
    assert ("api_keey",) in locations
    assert ("api_key",) in locations


@pytest.mark.parametrize(
    "construct",
    [
        lambda: ValidatedResource(api_key=SECRET, bogus=SECRET),
        lambda: ValidatedResource.model_validate({"api_key": SECRET, "bogus": SECRET}),
        lambda: ValidatedResource.model_validate_json(
            f'{{"api_key": "{SECRET}", "bogus": "{SECRET}"}}'
        ),
    ],
)
def test_outer_pydantic_errors_on_resources_hide_values(
    construct: Callable[[], Any],
) -> None:
    error = _validation_error(construct)
    _assert_value_free(error, "bogus", "Extra inputs are not permitted")
    assert error.errors()[0]["loc"] == ("bogus",)


def test_resource_missing_and_type_errors_hide_values() -> None:
    missing = _validation_error(
        lambda: ValidatedResource.model_validate({"headers": {"X-Key": SECRET}})
    )
    _assert_value_free(missing, "api_key", "required option is missing")
    assert missing.errors()[0]["loc"] == ("api_key",)

    wrong_type = _validation_error(
        lambda: ValidatedResource(api_key=SECRET, headers=SECRET)
    )
    _assert_value_free(wrong_type, "headers", "valid dictionary")
    assert wrong_type.errors()[0]["loc"] == ("headers",)


def test_outer_validator_messages_are_sanitized_and_keep_parameter_names() -> None:
    field_error = _validation_error(lambda: ValidatedResource(api_key="   "))
    _assert_value_free(field_error, "api_key", "must not be blank")
    assert field_error.errors()[0]["loc"] == ("api_key",)

    model_error = _validation_error(
        lambda: ValidatedResource(api_key=SECRET, headers={"X-Secret": SECRET})
    )
    _assert_value_free(model_error, "headers", "headers")
    assert "<redacted>" in str(model_error)


def test_sanitized_errors_match_native_shape_for_bridges() -> None:
    # Bridges like pemja format ``exc.args[0]`` when ``args`` is populated, so
    # sanitized errors must carry an empty ``args`` like natively raised ones.
    error = _validation_error(lambda: ValidatedResource(api_key="   "))
    assert error.args == ()
    assert "api_key must not be blank" in str(error)

    configuration_error = _validation_error(
        lambda: Options.from_arguments({"api_key": SECRET, "mode": SECRET})
    )
    assert configuration_error.args == ()
    assert "mode: expected one of [FAST]" in str(configuration_error)
    assert SECRET not in str(configuration_error)
